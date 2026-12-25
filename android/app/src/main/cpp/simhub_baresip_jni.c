#include <android/log.h>
#include <ctype.h>
#include <errno.h>
#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <re.h>
#include <rem.h>
#include <baresip.h>

#define LOG_TAG "BaresipNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#ifdef SIMHUB_HAS_RUST_DSP
typedef struct SimhubDsp SimhubDsp;
extern SimhubDsp *simhub_dsp_create(uint32_t sample_rate);
extern void simhub_dsp_process_tx_i16(SimhubDsp *ctx, int16_t *samples, size_t len, bool enable_denoise);
extern void simhub_dsp_destroy(SimhubDsp *ctx);
#endif

static atomic_bool g_denoise_enabled = true;

/*
 * Lock-free single-producer/single-consumer PCM ring buffers for stereo call recording
 * (L = local TX after DSP, R = remote RX before playback). Audio threads only perform
 * non-blocking memory copies so recording I/O can never stall real-time voice.
 */
#define REC_RING_CAP 65536u
#define REC_RING_MASK (REC_RING_CAP - 1u)

struct rec_ring {
    int16_t buf[REC_RING_CAP];
    atomic_uint_fast32_t head;
    atomic_uint_fast32_t tail;
    atomic_uint_fast32_t srate;
};

static atomic_bool g_rec_active = false;
static struct rec_ring g_rec_tx;
static struct rec_ring g_rec_rx;

static void rec_ring_reset(struct rec_ring *r) {
    atomic_store_explicit(&r->tail, 0, memory_order_relaxed);
    atomic_store_explicit(&r->head, 0, memory_order_release);
    atomic_store_explicit(&r->srate, 48000, memory_order_relaxed);
}

static uint32_t rec_ring_avail(const struct rec_ring *r) {
    uint32_t head = atomic_load_explicit(&r->head, memory_order_acquire);
    uint32_t tail = atomic_load_explicit(&r->tail, memory_order_relaxed);
    return head - tail;
}

static void rec_ring_push_mono(struct rec_ring *r, const int16_t *src, size_t count, uint8_t ch, uint32_t srate) {
    if (!src || count == 0 || ch == 0) return;
    if (srate > 0) {
        atomic_store_explicit(&r->srate, srate, memory_order_relaxed);
    }
    size_t frames = count / ch;
    uint32_t head = atomic_load_explicit(&r->head, memory_order_relaxed);
    uint32_t tail = atomic_load_explicit(&r->tail, memory_order_acquire);
    uint32_t free_slots = REC_RING_CAP - (head - tail);
    if (frames > free_slots) {
        frames = free_slots;
    }
    if (ch == 1) {
        for (size_t i = 0; i < frames; i++) {
            r->buf[(head + (uint32_t)i) & REC_RING_MASK] = src[i];
        }
    } else {
        for (size_t i = 0; i < frames; i++) {
            int32_t sum = 0;
            for (uint8_t c = 0; c < ch; c++) {
                sum += src[i * ch + c];
            }
            r->buf[(head + (uint32_t)i) & REC_RING_MASK] = (int16_t)(sum / ch);
        }
    }
    atomic_store_explicit(&r->head, head + (uint32_t)frames, memory_order_release);
}

static uint32_t rec_ring_pop_resampled(struct rec_ring *r, int16_t *dst, uint32_t out_frames, uint32_t target_srate) {
    uint32_t in_srate = atomic_load_explicit(&r->srate, memory_order_relaxed);
    if (in_srate == 0) in_srate = target_srate;
    uint32_t head = atomic_load_explicit(&r->head, memory_order_acquire);
    uint32_t tail = atomic_load_explicit(&r->tail, memory_order_relaxed);
    uint32_t avail = head - tail;
    if (avail == 0 || out_frames == 0) return 0;

    if (in_srate == target_srate) {
        uint32_t take = avail < out_frames ? avail : out_frames;
        for (uint32_t i = 0; i < take; i++) {
            dst[i] = r->buf[(tail + i) & REC_RING_MASK];
        }
        atomic_store_explicit(&r->tail, tail + take, memory_order_release);
        return take;
    }

    /* Linear resampling when codec sample rate differs from target (e.g. 8k/16k -> 48k). */
    double ratio = (double)in_srate / (double)target_srate;
    uint32_t max_out = (uint32_t)((double)avail / ratio);
    if (max_out > out_frames) max_out = out_frames;
    if (max_out == 0) return 0;

    uint32_t consumed = 0;
    for (uint32_t i = 0; i < max_out; i++) {
        double src_pos = (double)i * ratio;
        uint32_t idx0 = (uint32_t)src_pos;
        if (idx0 >= avail) idx0 = avail - 1;
        uint32_t idx1 = (idx0 + 1 < avail) ? (idx0 + 1) : idx0;
        double frac = src_pos - (double)idx0;
        int16_t s0 = r->buf[(tail + idx0) & REC_RING_MASK];
        int16_t s1 = r->buf[(tail + idx1) & REC_RING_MASK];
        dst[i] = (int16_t)((double)s0 * (1.0 - frac) + (double)s1 * frac);
    }
    consumed = (uint32_t)((double)max_out * ratio);
    if (consumed > avail) consumed = avail;
    if (consumed == 0 && max_out > 0) consumed = 1;
    atomic_store_explicit(&r->tail, tail + consumed, memory_order_release);
    return max_out;
}

struct simhub_dsp_enc {
    struct aufilt_enc_st af; /* base class */
#ifdef SIMHUB_HAS_RUST_DSP
    SimhubDsp *dsp;
#endif
    uint32_t srate;
    uint8_t ch;
};

struct simhub_dsp_dec {
    struct aufilt_dec_st af; /* base class */
    uint32_t srate;
    uint8_t ch;
};

static void simhub_dsp_enc_destructor(void *arg) {
    struct simhub_dsp_enc *st = (struct simhub_dsp_enc *)arg;
    list_unlink(&st->af.le);
#ifdef SIMHUB_HAS_RUST_DSP
    if (st->dsp) {
        simhub_dsp_destroy(st->dsp);
        st->dsp = NULL;
    }
#endif
}

static void simhub_dsp_dec_destructor(void *arg) {
    struct simhub_dsp_dec *st = (struct simhub_dsp_dec *)arg;
    list_unlink(&st->af.le);
}

static int simhub_dsp_enc_update(
    struct aufilt_enc_st **stp,
    void **ctx,
    const struct aufilt *af,
    struct aufilt_prm *prm,
    const struct audio *au
) {
    (void)ctx;
    (void)af;
    (void)au;
    if (!stp || !prm) return EINVAL;
    if (prm->fmt != AUFMT_S16LE || prm->ch == 0) {
        return 0;
    }
    struct simhub_dsp_enc *st = mem_zalloc(sizeof(*st), simhub_dsp_enc_destructor);
    if (!st) return ENOMEM;
    st->srate = prm->srate;
    st->ch = prm->ch;
#ifdef SIMHUB_HAS_RUST_DSP
    if (prm->ch == 1) {
        st->dsp = simhub_dsp_create(prm->srate);
        if (!st->dsp) {
            mem_deref(st);
            return ENOMEM;
        }
    }
#endif
    *stp = (struct aufilt_enc_st *)st;
    LOGI("simhub_dsp TX aufilt active: srate=%u ch=%u denoise=%d",
         prm->srate, prm->ch, atomic_load(&g_denoise_enabled) ? 1 : 0);
    return 0;
}

static int simhub_dsp_enc_process(struct aufilt_enc_st *st, struct auframe *af) {
    struct simhub_dsp_enc *enc = (struct simhub_dsp_enc *)st;
    if (!enc || !af || !af->sampv || af->sampc == 0) {
        return 0;
    }
    if (af->fmt == AUFMT_S16LE) {
#ifdef SIMHUB_HAS_RUST_DSP
        if (enc->dsp && af->ch == 1) {
            simhub_dsp_process_tx_i16(
                enc->dsp,
                (int16_t *)af->sampv,
                af->sampc,
                atomic_load(&g_denoise_enabled)
            );
        }
#endif
        if (atomic_load_explicit(&g_rec_active, memory_order_acquire)) {
            rec_ring_push_mono(
                &g_rec_tx,
                (const int16_t *)af->sampv,
                af->sampc,
                af->ch,
                af->srate > 0 ? af->srate : enc->srate
            );
        }
    }
    return 0;
}

static int simhub_dsp_dec_update(
    struct aufilt_dec_st **stp,
    void **ctx,
    const struct aufilt *af,
    struct aufilt_prm *prm,
    const struct audio *au
) {
    (void)ctx;
    (void)af;
    (void)au;
    if (!stp || !prm) return EINVAL;
    if (prm->fmt != AUFMT_S16LE || prm->ch == 0) {
        return 0;
    }
    struct simhub_dsp_dec *st = mem_zalloc(sizeof(*st), simhub_dsp_dec_destructor);
    if (!st) return ENOMEM;
    st->srate = prm->srate;
    st->ch = prm->ch;
    *stp = (struct aufilt_dec_st *)st;
    return 0;
}

static int simhub_dsp_dec_process(struct aufilt_dec_st *st, struct auframe *af) {
    struct simhub_dsp_dec *dec = (struct simhub_dsp_dec *)st;
    if (!dec || !af || !af->sampv || af->sampc == 0) {
        return 0;
    }
    if (af->fmt == AUFMT_S16LE && atomic_load_explicit(&g_rec_active, memory_order_acquire)) {
        rec_ring_push_mono(
            &g_rec_rx,
            (const int16_t *)af->sampv,
            af->sampc,
            af->ch,
            af->srate > 0 ? af->srate : dec->srate
        );
    }
    return 0;
}

static struct aufilt g_simhub_dsp_filt = {
    .name = "simhub_dsp",
    .encupdh = simhub_dsp_enc_update,
    .ench = simhub_dsp_enc_process,
    .decupdh = simhub_dsp_dec_update,
    .dech = simhub_dsp_dec_process,
};
static bool g_simhub_dsp_registered = false;

static JavaVM *g_jvm = NULL;
static pthread_mutex_t g_state_mu = PTHREAD_MUTEX_INITIALIZER;
static atomic_bool g_running = false;
static pthread_t g_re_thread;
static bool g_re_thread_started = false;

static jobject g_callback = NULL;
static jmethodID g_mid_on_ua_event = NULL;
static jmethodID g_mid_on_incoming_invite = NULL;
static jmethodID g_mid_on_call_reasons = NULL;
static jmethodID g_mid_on_call_event = NULL;
static jmethodID g_mid_on_audio_recorder_session_id = NULL;
static jmethodID g_mid_on_options_result = NULL;

static void android_log_handler(uint32_t level, const char *msg) {
    if (!msg || !msg[0]) return;
    int prio = ANDROID_LOG_INFO;
    if (level >= LEVEL_ERROR) {
        prio = ANDROID_LOG_ERROR;
    } else if (level >= LEVEL_WARN) {
        prio = ANDROID_LOG_WARN;
    } else if (level == LEVEL_DEBUG) {
        prio = ANDROID_LOG_DEBUG;
    }
    __android_log_print(prio, "Baresip", "%s", msg);
}

static struct log g_android_log = {
    .h = android_log_handler,
};

static JNIEnv *attach_jni_env(bool *did_attach) {
    *did_attach = false;
    if (!g_jvm) return NULL;
    JNIEnv *env = NULL;
    jint rc = (*g_jvm)->GetEnv(g_jvm, (void **)&env, JNI_VERSION_1_6);
    if (rc == JNI_OK) {
        return env;
    }
    if (rc == JNI_EDETACHED) {
        if ((*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL) == JNI_OK) {
            *did_attach = true;
            return env;
        }
    }
    return NULL;
}

static void detach_jni_env(bool did_attach) {
    if (did_attach && g_jvm) {
        (*g_jvm)->DetachCurrentThread(g_jvm);
    }
}

static jstring safe_new_jstring(JNIEnv *env, const char *s) {
    return (*env)->NewStringUTF(env, s ? s : "");
}

/*
 * Handle validation helpers — MUST be called while holding re_thread_enter().
 * Prevents Use-After-Free when Kotlin sends commands for a UA or call that
 * baresip concurrently closed and freed on the re_main thread.
 */
static struct ua *find_live_ua(jlong uaPtr) {
    if (uaPtr == 0) return NULL;
    const void *target = (const void *)(uintptr_t)uaPtr;
    struct le *le;
    for (le = list_head(uag_list()); le != NULL; le = le->next) {
        if (le->data == target) {
            return (struct ua *)le->data;
        }
    }
    return NULL;
}

static struct call *find_live_call(jlong uaPtr, jlong callPtr, struct ua **out_ua) {
    if (callPtr == 0) return NULL;
    const void *target = (const void *)(uintptr_t)callPtr;
    struct ua *ua = find_live_ua(uaPtr);
    if (ua != NULL) {
        struct le *cle;
        for (cle = list_head(ua_calls(ua)); cle != NULL; cle = cle->next) {
            if (cle->data == target) {
                if (out_ua) *out_ua = ua;
                return (struct call *)cle->data;
            }
        }
    }
    struct le *ule;
    for (ule = list_head(uag_list()); ule != NULL; ule = ule->next) {
        struct ua *u = (struct ua *)ule->data;
        struct le *cle;
        for (cle = list_head(ua_calls(u)); cle != NULL; cle = cle->next) {
            if (cle->data == target) {
                if (out_ua) *out_ua = u;
                return (struct call *)cle->data;
            }
        }
    }
    return NULL;
}

struct hdr_pack_ctx {
    char *buf;
    size_t cap;
    size_t len;
};

static void pack_append_line(struct hdr_pack_ctx *ctx, const char *name, const struct pl *val) {
    if (!ctx || !name || !val || !val->p || val->l == 0) return;
    size_t nlen = strlen(name);
    size_t need = nlen + 2 + val->l + 1;
    if (ctx->len + need >= ctx->cap) return;
    memcpy(ctx->buf + ctx->len, name, nlen);
    ctx->len += nlen;
    ctx->buf[ctx->len++] = ':';
    ctx->buf[ctx->len++] = ' ';
    memcpy(ctx->buf + ctx->len, val->p, val->l);
    ctx->len += val->l;
    ctx->buf[ctx->len++] = '\n';
    ctx->buf[ctx->len] = '\0';
}

static bool pack_reason_hdr_cb(const struct sip_hdr *hdr, const struct sip_msg *msg, void *arg) {
    (void)msg;
    struct hdr_pack_ctx *ctx = (struct hdr_pack_ctx *)arg;
    if (hdr) {
        pack_append_line(ctx, "Reason", &hdr->val);
    }
    return false;
}

static void pack_simhub_headers(const struct sip_msg *msg, char *out, size_t out_cap) {
    if (!out || out_cap == 0) return;
    out[0] = '\0';
    if (!msg) return;

    struct hdr_pack_ctx ctx = { .buf = out, .cap = out_cap, .len = 0 };
    static const char *kHeaders[] = {
        "X-SimHub-Line-Id",
        "X-SimHub-Peer-Number",
        "X-SimHub-Own-Number",
        "X-SimHub-Transfer",
        "X-SimHub-Transfer-Reason",
        "X-SimHub-Risk-Level",
        "X-SimHub-Risk-Tag",
        "X-SimHub-Call-Id",
        "P-Asserted-Identity",
    };
    for (size_t i = 0; i < sizeof(kHeaders) / sizeof(kHeaders[0]); ++i) {
        const struct sip_hdr *h = sip_msg_xhdr(msg, kHeaders[i]);
        if (h) {
            pack_append_line(&ctx, kHeaders[i], &h->val);
        }
    }
    sip_msg_xhdr_apply(msg, true, "Reason", pack_reason_hdr_cb, &ctx);
}

static bool header_name_equals_ci(const char *line, size_t name_len, const char *expected) {
    size_t elen = strlen(expected);
    if (name_len != elen) return false;
    for (size_t i = 0; i < elen; ++i) {
        if (tolower((unsigned char)line[i]) != tolower((unsigned char)expected[i])) {
            return false;
        }
    }
    return true;
}

/*
 * Passively inspects inbound SIP packets for `Reason:` headers (which may appear
 * multiple times on CANCEL, BYE, or 4xx-6xx failure responses, e.g. both Q.850
 * and SIP;text="CARRIER_BUSY") and forwards them keyed by Call-ID to Kotlin.
 */
static void on_sip_trace(
    bool tx,
    enum sip_transp tp,
    const struct sa *src,
    const struct sa *dst,
    const uint8_t *pkt,
    size_t len,
    void *arg
) {
    (void)tp;
    (void)src;
    (void)dst;
    (void)arg;
    if (tx || !pkt || len < 16 || !g_callback || !g_mid_on_call_reasons) return;

    const char *p = (const char *)pkt;
    const char *end = p + len;

    char callid_buf[256] = {0};
    char reasons_buf[2048] = {0};
    size_t reasons_len = 0;

    /* Skip request/status line */
    const char *nl = memchr(p, '\n', (size_t)(end - p));
    if (!nl) return;
    const char *line = nl + 1;

    while (line < end) {
        const char *line_end = memchr(line, '\n', (size_t)(end - line));
        const char *next_line = line_end ? (line_end + 1) : end;
        const char *trim_end = line_end ? line_end : end;
        if (trim_end > line && trim_end[-1] == '\r') {
            trim_end--;
        }
        /* Blank line terminates SIP header block */
        if (trim_end == line) {
            break;
        }

        const char *colon = memchr(line, ':', (size_t)(trim_end - line));
        if (colon && colon > line) {
            const char *name_end = colon;
            while (name_end > line && (name_end[-1] == ' ' || name_end[-1] == '\t')) {
                name_end--;
            }
            size_t name_len = (size_t)(name_end - line);
            const char *val = colon + 1;
            while (val < trim_end && (*val == ' ' || *val == '\t')) {
                val++;
            }
            while (trim_end > val && (trim_end[-1] == ' ' || trim_end[-1] == '\t')) {
                trim_end--;
            }
            size_t val_len = (size_t)(trim_end - val);

            if (val_len > 0) {
                if (callid_buf[0] == '\0' &&
                    (header_name_equals_ci(line, name_len, "Call-ID") ||
                     header_name_equals_ci(line, name_len, "i"))) {
                    size_t copy_n = val_len < sizeof(callid_buf) - 1 ? val_len : sizeof(callid_buf) - 1;
                    memcpy(callid_buf, val, copy_n);
                    callid_buf[copy_n] = '\0';
                } else if (header_name_equals_ci(line, name_len, "Reason")) {
                    size_t need = 8 + val_len + 1;
                    if (reasons_len + need < sizeof(reasons_buf)) {
                        memcpy(reasons_buf + reasons_len, "Reason: ", 8);
                        reasons_len += 8;
                        memcpy(reasons_buf + reasons_len, val, val_len);
                        reasons_len += val_len;
                        reasons_buf[reasons_len++] = '\n';
                        reasons_buf[reasons_len] = '\0';
                    }
                }
            }
        }
        line = next_line;
    }

    if (callid_buf[0] == '\0' || reasons_len == 0) {
        return;
    }

    bool did_attach = false;
    JNIEnv *env = attach_jni_env(&did_attach);
    if (!env) return;

    jstring j_cid = safe_new_jstring(env, callid_buf);
    jstring j_reasons = safe_new_jstring(env, reasons_buf);
    (*env)->CallVoidMethod(env, g_callback, g_mid_on_call_reasons, j_cid, j_reasons);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
    }
    (*env)->DeleteLocalRef(env, j_cid);
    (*env)->DeleteLocalRef(env, j_reasons);
    detach_jni_env(did_attach);
}

static void on_bevent(enum bevent_ev ev, struct bevent *event, void *arg) {
    (void)arg;
    if (!g_callback) return;

    bool did_attach = false;
    JNIEnv *env = attach_jni_env(&did_attach);
    if (!env) return;

    if (ev == BEVENT_SIPSESS_CONN) {
        const struct sip_msg *msg = bevent_get_msg(event);
        struct ua *ua = msg ? uag_find_msg(msg) : bevent_get_ua(event);
        if (msg && ua) {
            char callid_buf[256] = {0};
            char from_buf[256] = {0};
            char hdrs_buf[4096] = {0};
            if (msg->callid.p && msg->callid.l > 0) {
                size_t n = msg->callid.l < sizeof(callid_buf) - 1 ? msg->callid.l : sizeof(callid_buf) - 1;
                memcpy(callid_buf, msg->callid.p, n);
            }
            if (msg->from.auri.p && msg->from.auri.l > 0) {
                size_t n = msg->from.auri.l < sizeof(from_buf) - 1 ? msg->from.auri.l : sizeof(from_buf) - 1;
                memcpy(from_buf, msg->from.auri.p, n);
            }
            pack_simhub_headers(msg, hdrs_buf, sizeof(hdrs_buf));

            jstring j_callid = safe_new_jstring(env, callid_buf);
            jstring j_from = safe_new_jstring(env, from_buf);
            jstring j_hdrs = safe_new_jstring(env, hdrs_buf);
            jint decision = (*env)->CallIntMethod(
                env,
                g_callback,
                g_mid_on_incoming_invite,
                (jlong)(uintptr_t)ua,
                j_callid,
                j_from,
                j_hdrs
            );
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionClear(env);
                decision = 500;
            }
            (*env)->DeleteLocalRef(env, j_callid);
            (*env)->DeleteLocalRef(env, j_from);
            (*env)->DeleteLocalRef(env, j_hdrs);

            if (decision == 0) {
                int err = ua_accept(ua, msg);
                if (err != 0) {
                    LOGW("ua_accept failed: %d", err);
                    sip_treply(NULL, uag_sip(), msg, 500, "Accept Failed");
                }
            } else {
                uint16_t scode = (decision >= 400 && decision <= 699) ? (uint16_t)decision : 486;
                const char *reason = (scode == 486) ? "Busy Here" : (scode == 603 ? "Decline" : "Rejected");
                sip_treply(NULL, uag_sip(), msg, scode, reason);
            }
        }
        detach_jni_env(did_attach);
        return;
    }

    const char *ev_name = bevent_str(ev);
    const char *text = bevent_get_text(event);
    struct ua *ua = bevent_get_ua(event);
    struct call *call = bevent_get_call(event);

    switch (ev) {
        case BEVENT_REGISTERING:
        case BEVENT_REGISTER_OK:
        case BEVENT_REGISTER_FAIL:
        case BEVENT_UNREGISTERING:
        case BEVENT_FALLBACK_OK:
        case BEVENT_FALLBACK_FAIL:
        case BEVENT_EXIT: {
            jstring j_ev = safe_new_jstring(env, ev_name);
            jstring j_txt = safe_new_jstring(env, text);
            (*env)->CallVoidMethod(
                env,
                g_callback,
                g_mid_on_ua_event,
                j_ev,
                (jlong)(uintptr_t)ua,
                j_txt
            );
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionClear(env);
            }
            (*env)->DeleteLocalRef(env, j_ev);
            (*env)->DeleteLocalRef(env, j_txt);
            break;
        }
        case BEVENT_CALL_INCOMING:
        case BEVENT_CALL_OUTGOING:
        case BEVENT_CALL_RINGING:
        case BEVENT_CALL_PROGRESS:
        case BEVENT_CALL_ANSWERED:
        case BEVENT_CALL_ESTABLISHED:
        case BEVENT_CALL_CLOSED:
        case BEVENT_CALL_HOLD:
        case BEVENT_CALL_RESUME:
        case BEVENT_AUDIO_ERROR: {
            if (!ua && call) {
                ua = call_get_ua(call);
            }
            const char *cid = call ? call_id(call) : "";
            const char *peer = call ? call_peeruri(call) : "";
            uint16_t scode = call ? call_scode(call) : 0;

            jstring j_ev = safe_new_jstring(env, ev_name);
            jstring j_cid = safe_new_jstring(env, cid);
            jstring j_peer = safe_new_jstring(env, peer);
            jstring j_txt = safe_new_jstring(env, text);
            (*env)->CallVoidMethod(
                env,
                g_callback,
                g_mid_on_call_event,
                j_ev,
                (jlong)(uintptr_t)ua,
                (jlong)(uintptr_t)call,
                j_cid,
                j_peer,
                (jint)scode,
                j_txt
            );
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionClear(env);
            }
            (*env)->DeleteLocalRef(env, j_ev);
            (*env)->DeleteLocalRef(env, j_cid);
            (*env)->DeleteLocalRef(env, j_peer);
            (*env)->DeleteLocalRef(env, j_txt);
            break;
        }
        case BEVENT_MODULE: {
            /* aaudio emits "aaudio,recorder sessionid,<id>" when capture stream starts */
            if (text && strncmp(text, "aaudio,recorder sessionid,", 26) == 0 &&
                g_mid_on_audio_recorder_session_id) {
                int sid = atoi(text + 26);
                if (sid > 0) {
                    (*env)->CallVoidMethod(
                        env,
                        g_callback,
                        g_mid_on_audio_recorder_session_id,
                        (jint)sid
                    );
                    if ((*env)->ExceptionCheck(env)) {
                        (*env)->ExceptionClear(env);
                    }
                }
            }
            break;
        }
        default:
            break;
    }

    detach_jni_env(did_attach);
}

static void on_options_resp(int err, const struct sip_msg *msg, void *arg) {
    if (!g_callback) return;
    bool did_attach = false;
    JNIEnv *env = attach_jni_env(&did_attach);
    if (!env) return;

    jint scode = (msg != NULL) ? (jint)msg->scode : 0;
    (*env)->CallVoidMethod(
        env,
        g_callback,
        g_mid_on_options_result,
        (jlong)(uintptr_t)arg,
        (jint)err,
        scode
    );
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
    }
    detach_jni_env(did_attach);
}

static void *re_main_thread(void *arg) {
    (void)arg;
    LOGI("baresip re_main loop starting");
    re_main(NULL);
    LOGI("baresip re_main loop exited");
    return NULL;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_jvm = vm;
    return JNI_VERSION_1_6;
}

JNIEXPORT jint JNICALL
Java_local_simhub_phone_sip_BaresipNative_nativeStart(
    JNIEnv *env,
    jobject thiz,
    jstring jConfigText,
    jobject jCallback
) {
    (void)thiz;
    pthread_mutex_lock(&g_state_mu);
    if (atomic_load(&g_running)) {
        pthread_mutex_unlock(&g_state_mu);
        return 0;
    }

    jclass cb_cls = (*env)->GetObjectClass(env, jCallback);
    if (!cb_cls) {
        pthread_mutex_unlock(&g_state_mu);
        return -1;
    }
    g_mid_on_ua_event = (*env)->GetMethodID(
        env, cb_cls, "onUaEvent", "(Ljava/lang/String;JLjava/lang/String;)V");
    g_mid_on_incoming_invite = (*env)->GetMethodID(
        env, cb_cls, "onIncomingInvite", "(JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;)I");
    g_mid_on_call_reasons = (*env)->GetMethodID(
        env, cb_cls, "onCallReasonHeaders", "(Ljava/lang/String;Ljava/lang/String;)V");
    g_mid_on_call_event = (*env)->GetMethodID(
        env, cb_cls, "onCallEvent", "(Ljava/lang/String;JJLjava/lang/String;Ljava/lang/String;ILjava/lang/String;)V");
    g_mid_on_audio_recorder_session_id = (*env)->GetMethodID(
        env, cb_cls, "onAudioRecorderSessionId", "(I)V");
    g_mid_on_options_result = (*env)->GetMethodID(
        env, cb_cls, "onOptionsResult", "(JII)V");
    (*env)->DeleteLocalRef(env, cb_cls);

    if (!g_mid_on_ua_event || !g_mid_on_incoming_invite ||
        !g_mid_on_call_reasons || !g_mid_on_call_event ||
        !g_mid_on_audio_recorder_session_id || !g_mid_on_options_result) {
        LOGE("failed to resolve BaresipEventSink callback methods");
        pthread_mutex_unlock(&g_state_mu);
        return -2;
    }

    g_callback = (*env)->NewGlobalRef(env, jCallback);

    int err = libre_init();
    if (err != 0) {
        LOGE("libre_init failed: %d", err);
        (*env)->DeleteGlobalRef(env, g_callback);
        g_callback = NULL;
        pthread_mutex_unlock(&g_state_mu);
        return err;
    }

    log_enable_stdout(false);
    log_enable_info(true);
    log_register_handler(&g_android_log);

    const char *cfg_utf = (*env)->GetStringUTFChars(env, jConfigText, NULL);
    if (cfg_utf) {
        err = conf_configure_buf((const uint8_t *)cfg_utf, strlen(cfg_utf));
        (*env)->ReleaseStringUTFChars(env, jConfigText, cfg_utf);
    }
    if (err != 0) {
        LOGW("conf_configure_buf returned %d", err);
    }

    struct config *cfg = conf_config();
    if (cfg) {
        cfg->call.accept = false;
    }

    err = baresip_init(cfg);
    if (err != 0) {
        LOGE("baresip_init failed: %d", err);
        goto fail;
    }

    if (!g_simhub_dsp_registered) {
        aufilt_register(baresip_aufiltl(), &g_simhub_dsp_filt);
        g_simhub_dsp_registered = true;
    }

    err = ua_init("SimHubPhone/baresip", true, true, true);
    if (err != 0) {
        LOGE("ua_init failed: %d", err);
        goto fail_baresip;
    }

    if (uag_sip() != NULL) {
        sip_set_trace_handler(uag_sip(), on_sip_trace);
    }

    err = conf_modules();
    if (err != 0) {
        LOGW("conf_modules returned %d", err);
    }

    err = bevent_register(on_bevent, NULL);
    if (err != 0) {
        LOGE("bevent_register failed: %d", err);
        goto fail_ua;
    }

    if (pthread_create(&g_re_thread, NULL, re_main_thread, NULL) != 0) {
        LOGE("pthread_create for re_main failed");
        bevent_unregister(on_bevent);
        err = -3;
        goto fail_ua;
    }

    g_re_thread_started = true;
    atomic_store(&g_running, true);
    pthread_mutex_unlock(&g_state_mu);
    LOGI("baresip engine started");
    return 0;

fail_ua:
    if (uag_sip() != NULL) {
        sip_set_trace_handler(uag_sip(), NULL);
    }
    ua_close();
    mod_close();
fail_baresip:
    if (g_simhub_dsp_registered) {
        aufilt_unregister(&g_simhub_dsp_filt);
        g_simhub_dsp_registered = false;
    }
    baresip_close();
fail:
    log_unregister_handler(&g_android_log);
    libre_close();
    if (g_callback) {
        (*env)->DeleteGlobalRef(env, g_callback);
        g_callback = NULL;
    }
    pthread_mutex_unlock(&g_state_mu);
    return err;
}

JNIEXPORT void JNICALL
Java_local_simhub_phone_sip_BaresipNative_nativeStop(JNIEnv *env, jobject thiz) {
    (void)thiz;
    pthread_mutex_lock(&g_state_mu);
    if (!atomic_load(&g_running)) {
        pthread_mutex_unlock(&g_state_mu);
        return;
    }
    atomic_store(&g_running, false);
    pthread_mutex_unlock(&g_state_mu);

    re_thread_enter();
    if (uag_sip() != NULL) {
        sip_set_trace_handler(uag_sip(), NULL);
    }
    ua_stop_all(true);
    re_cancel();
    re_thread_leave();

    if (g_re_thread_started) {
        pthread_join(g_re_thread, NULL);
        g_re_thread_started = false;
    }

    atomic_store_explicit(&g_rec_active, false, memory_order_release);
    bevent_unregister(on_bevent);
    ua_close();
    mod_close();
    if (g_simhub_dsp_registered) {
        aufilt_unregister(&g_simhub_dsp_filt);
        g_simhub_dsp_registered = false;
    }
    baresip_close();
    log_unregister_handler(&g_android_log);
    libre_close();

    pthread_mutex_lock(&g_state_mu);
    if (g_callback) {
        (*env)->DeleteGlobalRef(env, g_callback);
        g_callback = NULL;
    }
    pthread_mutex_unlock(&g_state_mu);
    LOGI("baresip engine stopped");
}

JNIEXPORT jint JNICALL
Java_local_simhub_phone_sip_BaresipNative_nativeSetDnsServers(
    JNIEnv *env,
    jobject thiz,
    jobjectArray jServers
) {
    (void)thiz;
    if (!atomic_load(&g_running) || !jServers) return -1;
    jsize count = (*env)->GetArrayLength(env, jServers);
    if (count <= 0) return 0;
    if (count > 8) count = 8;

    struct sa nsv[8];
    size_t valid = 0;
    for (jsize i = 0; i < count; ++i) {
        jstring item = (jstring)(*env)->GetObjectArrayElement(env, jServers, i);
        if (!item) continue;
        const char *addr = (*env)->GetStringUTFChars(env, item, NULL);
        if (addr && sa_set_str(&nsv[valid], addr, 53) == 0) {
            valid++;
        }
        if (addr) (*env)->ReleaseStringUTFChars(env, item, addr);
        (*env)->DeleteLocalRef(env, item);
    }
    if (valid == 0) return 0;

    re_thread_enter();
    int err = atomic_load(&g_running) ? net_use_nameserver(baresip_network(), nsv, valid) : -1;
    re_thread_leave();
    return err;
}

JNIEXPORT jint JNICALL
Java_local_simhub_phone_sip_BaresipNative_nativeSetLocalAddresses(
    JNIEnv *env,
    jobject thiz,
    jobjectArray jIfnames,
    jobjectArray jAddrs
) {
    (void)thiz;
    if (!atomic_load(&g_running)) return -1;
    jsize count = (jIfnames && jAddrs) ? (*env)->GetArrayLength(env, jAddrs) : 0;
    jsize if_count = jIfnames ? (*env)->GetArrayLength(env, jIfnames) : 0;
    if (if_count < count) count = if_count;
    if (count > 16) count = 16;

    struct sa addrs[16];
    char ifnames[16][64];
    int valid = 0;

    for (jsize i = 0; i < count; i++) {
        jstring jIf = (jstring)(*env)->GetObjectArrayElement(env, jIfnames, i);
        jstring jIp = (jstring)(*env)->GetObjectArrayElement(env, jAddrs, i);
        if (jIf && jIp) {
            const char *if_s = (*env)->GetStringUTFChars(env, jIf, NULL);
            const char *ip_s = (*env)->GetStringUTFChars(env, jIp, NULL);
            if (if_s && ip_s && *if_s && *ip_s) {
                struct sa sa;
                if (sa_set_str(&sa, ip_s, 0) == 0 && !sa_is_loopback(&sa) && !sa_is_linklocal(&sa)) {
                    addrs[valid] = sa;
                    snprintf(ifnames[valid], sizeof(ifnames[valid]), "%s", if_s);
                    valid++;
                }
            }
            if (if_s) (*env)->ReleaseStringUTFChars(env, jIf, if_s);
            if (ip_s) (*env)->ReleaseStringUTFChars(env, jIp, ip_s);
        }
        if (jIf) (*env)->DeleteLocalRef(env, jIf);
        if (jIp) (*env)->DeleteLocalRef(env, jIp);
    }

    re_thread_enter();
    int err = -1;
    if (atomic_load(&g_running)) {
        struct network *net = baresip_network();
        if (net != NULL) {
            net_flush_addresses(net);
            err = 0;
            for (int i = 0; i < valid; i++) {
                int add_err = net_add_address_ifname(net, &addrs[i], ifnames[i]);
                if (add_err != 0) {
                    LOGW("net_add_address_ifname(%s, idx=%d) err=%d", ifnames[i], i, add_err);
                }
            }
        }
    }
    re_thread_leave();
    LOGI("updated baresip local addresses count=%d err=%d", valid, err);
    return err;
}

JNIEXPORT jlong JNICALL
Java_local_simhub_phone_sip_BaresipNative_nativeUaAlloc(
    JNIEnv *env,
    jobject thiz,
    jstring jAor
) {
    (void)thiz;
    if (!atomic_load(&g_running) || !jAor) return 0;
    const char *aor = (*env)->GetStringUTFChars(env, jAor, NULL);
    if (!aor) return 0;

    struct ua *ua = NULL;
    int err = -1;
    re_thread_enter();
    if (atomic_load(&g_running)) {
        err = ua_alloc(&ua, aor);
    }
    re_thread_leave();

    (*env)->ReleaseStringUTFChars(env, jAor, aor);
    if (err != 0 || !ua) {
        LOGE("ua_alloc failed: %d", err);
        return 0;
    }
    return (jlong)(uintptr_t)ua;
}

JNIEXPORT jint JNICALL
Java_local_simhub_phone_sip_BaresipNative_nativeUaRegister(
    JNIEnv *env,
    jobject thiz,
    jlong uaPtr
) {
    (void)env;
    (void)thiz;
    if (!atomic_load(&g_running) || uaPtr == 0) return -1;
    int err = -1;
    re_thread_enter();
    struct ua *ua = atomic_load(&g_running) ? find_live_ua(uaPtr) : NULL;
    if (ua != NULL) {
        err = ua_register(ua);
    }
    re_thread_leave();
    return err;
}

JNIEXPORT void JNICALL
Java_local_simhub_phone_sip_BaresipNative_nativeUaUnregister(
    JNIEnv *env,
    jobject thiz,
    jlong uaPtr
) {
    (void)env;
    (void)thiz;
    if (!atomic_load(&g_running) || uaPtr == 0) return;
    re_thread_enter();
    struct ua *ua = atomic_load(&g_running) ? find_live_ua(uaPtr) : NULL;
    if (ua != NULL) {
        ua_unregister(ua);
    }
    re_thread_leave();
}

JNIEXPORT void JNICALL
Java_local_simhub_phone_sip_BaresipNative_nativeUaDestroy(
    JNIEnv *env,
    jobject thiz,
    jlong uaPtr
) {
    (void)env;
    (void)thiz;
    if (!atomic_load(&g_running) || uaPtr == 0) return;
    re_thread_enter();
    struct ua *ua = atomic_load(&g_running) ? find_live_ua(uaPtr) : NULL;
    if (ua != NULL) {
        ua_destroy(ua);
    }
    re_thread_leave();
}

JNIEXPORT jint JNICALL
Java_local_simhub_phone_sip_BaresipNative_nativeUaSendOptions(
    JNIEnv *env,
    jobject thiz,
    jlong uaPtr,
    jstring jUri
) {
    (void)thiz;
    if (!atomic_load(&g_running) || uaPtr == 0 || !jUri) return -1;
    const char *uri_s = (*env)->GetStringUTFChars(env, jUri, NULL);
    if (!uri_s) return -1;

    int err = -1;
    re_thread_enter();
    struct ua *ua = atomic_load(&g_running) ? find_live_ua(uaPtr) : NULL;
    if (ua != NULL) {
        err = ua_options_send(ua, uri_s, on_options_resp, ua);
    }
    re_thread_leave();

    (*env)->ReleaseStringUTFChars(env, jUri, uri_s);
    return err;
}

JNIEXPORT jint JNICALL
Java_local_simhub_phone_sip_BaresipNative_nativeResetTransports(
    JNIEnv *env,
    jobject thiz,
    jboolean reRegister,
    jboolean reinvite
) {
    (void)env;
    (void)thiz;
    if (!atomic_load(&g_running)) return -1;
    int err = -1;
    re_thread_enter();
    if (atomic_load(&g_running)) {
        err = uag_reset_transp(reRegister == JNI_TRUE, reinvite == JNI_TRUE);
    }
    re_thread_leave();
    return err;
}

/* ua_connect copies the headers to the new call. Hold the libre lock
 * through removal so neither another INVITE nor a REGISTER inherits them. */
JNIEXPORT jint JNICALL
Java_local_simhub_phone_sip_BaresipNative_nativeDialWithCaller(
    JNIEnv *env, jobject thiz, jlong uaPtr, jstring target, jstring caller,
    jlongArray result
) {
    (void)thiz;
    if (!uaPtr || !target || !caller || !result || (*env)->GetArrayLength(env, result) != 1)
        return EINVAL;
    if (!atomic_load(&g_running)) return ENOTCONN;
    const char *uri = (*env)->GetStringUTFChars(env, target, NULL);
    if (!uri) return ENOMEM;
    const char *from = (*env)->GetStringUTFChars(env, caller, NULL);
    if (!from) {
        (*env)->ReleaseStringUTFChars(env, target, uri);
        return ENOMEM;
    }

    int err = ENOTCONN;
    struct call *call = NULL;
    struct pl name = PL("X-SimHub-From-Number");
    re_thread_enter();
    struct ua *ua = atomic_load(&g_running) ? find_live_ua(uaPtr) : NULL;
    /* Recheck inside the same re_main lock as ua_connect. The UI snapshot may be stale. */
    if (ua && ua_isregistered(ua)) {
        err = ua_rm_custom_hdr(ua, &name);
        if (!err && *from) {
            struct pl value;
            pl_set_str(&value, from);
            err = ua_add_custom_hdr(ua, &name, &value);
        }
        if (!err) err = ua_connect(ua, &call, NULL, uri, VIDMODE_OFF);
        if (*from) ua_rm_custom_hdr(ua, &name);
    }
    re_thread_leave();
    (*env)->ReleaseStringUTFChars(env, caller, from);
    (*env)->ReleaseStringUTFChars(env, target, uri);
    if (err || !call) return err ? err : EIO;
    jlong ptr = (jlong)(uintptr_t)call;
    (*env)->SetLongArrayRegion(env, result, 0, 1, &ptr);
    return 0;
}

JNIEXPORT jint JNICALL
Java_local_simhub_phone_sip_BaresipNative_nativeAnswer(
    JNIEnv *env,
    jobject thiz,
    jlong uaPtr,
    jlong callPtr
) {
    (void)env;
    (void)thiz;
    if (!atomic_load(&g_running) || callPtr == 0) return -1;
    int err = -1;
    re_thread_enter();
    struct ua *live_ua = NULL;
    struct call *call = atomic_load(&g_running) ? find_live_call(uaPtr, callPtr, &live_ua) : NULL;
    if (call != NULL && live_ua != NULL) {
        err = ua_answer(live_ua, call, VIDMODE_OFF);
    }
    re_thread_leave();
    return err;
}

JNIEXPORT void JNICALL
Java_local_simhub_phone_sip_BaresipNative_nativeHangup(
    JNIEnv *env,
    jobject thiz,
    jlong uaPtr,
    jlong callPtr,
    jint code,
    jstring jReason
) {
    (void)thiz;
    if (!atomic_load(&g_running) || callPtr == 0) return;
    const char *reason_s = jReason ? (*env)->GetStringUTFChars(env, jReason, NULL) : NULL;
    uint16_t scode = (code >= 400 && code <= 699) ? (uint16_t)code : 0;

    re_thread_enter();
    struct ua *live_ua = NULL;
    struct call *call = atomic_load(&g_running) ? find_live_call(uaPtr, callPtr, &live_ua) : NULL;
    if (call != NULL) {
        if (live_ua != NULL) {
            ua_hangup(live_ua, call, scode, (reason_s && reason_s[0]) ? reason_s : NULL);
        } else {
            call_hangup(call, scode, (reason_s && reason_s[0]) ? reason_s : NULL);
        }
    }
    re_thread_leave();

    if (reason_s) (*env)->ReleaseStringUTFChars(env, jReason, reason_s);
}

JNIEXPORT jint JNICALL
Java_local_simhub_phone_sip_BaresipNative_nativeSetMute(
    JNIEnv *env,
    jobject thiz,
    jlong callPtr,
    jboolean muted
) {
    (void)env;
    (void)thiz;
    if (!atomic_load(&g_running) || callPtr == 0) return -1;
    int rc = -1;
    re_thread_enter();
    struct call *call = atomic_load(&g_running) ? find_live_call(0, callPtr, NULL) : NULL;
    if (call != NULL) {
        struct audio *au = call_audio(call);
        if (au != NULL) {
            audio_mute(au, muted == JNI_TRUE);
            rc = 0;
        } else {
            rc = -2;
        }
    }
    re_thread_leave();
    return rc;
}

JNIEXPORT jint JNICALL
Java_local_simhub_phone_sip_BaresipNative_nativeSetHold(
    JNIEnv *env,
    jobject thiz,
    jlong callPtr,
    jboolean hold
) {
    (void)env;
    (void)thiz;
    if (!atomic_load(&g_running) || callPtr == 0) return -1;
    int err = -1;
    re_thread_enter();
    struct call *call = atomic_load(&g_running) ? find_live_call(0, callPtr, NULL) : NULL;
    if (call != NULL) {
        err = call_hold(call, hold == JNI_TRUE);
    }
    re_thread_leave();
    return err;
}

JNIEXPORT jint JNICALL
Java_local_simhub_phone_sip_BaresipNative_nativeSendDtmf(
    JNIEnv *env,
    jobject thiz,
    jlong callPtr,
    jchar digit
) {
    (void)env;
    (void)thiz;
    if (!atomic_load(&g_running) || callPtr == 0) return -1;
    int err = -1;
    re_thread_enter();
    struct call *call = atomic_load(&g_running) ? find_live_call(0, callPtr, NULL) : NULL;
    if (call != NULL) {
        err = call_send_digit(call, (char)digit);
    }
    re_thread_leave();
    return err;
}

JNIEXPORT void JNICALL
Java_local_simhub_phone_sip_BaresipNative_nativeSetNoiseSuppression(
    JNIEnv *env,
    jobject thiz,
    jboolean enabled
) {
    (void)env;
    (void)thiz;
    atomic_store(&g_denoise_enabled, enabled == JNI_TRUE);
    LOGI("simhub_dsp noise suppression=%d", enabled == JNI_TRUE ? 1 : 0);
}

JNIEXPORT jint JNICALL
Java_local_simhub_phone_sip_BaresipNative_nativeStartRecording(
    JNIEnv *env,
    jobject thiz
) {
    (void)env;
    (void)thiz;
    if (!atomic_load(&g_running)) return -1;
    atomic_store_explicit(&g_rec_active, false, memory_order_release);
    rec_ring_reset(&g_rec_tx);
    rec_ring_reset(&g_rec_rx);
    atomic_store_explicit(&g_rec_active, true, memory_order_release);
    LOGI("simhub call recording tap started");
    return 0;
}

JNIEXPORT void JNICALL
Java_local_simhub_phone_sip_BaresipNative_nativeStopRecording(
    JNIEnv *env,
    jobject thiz
) {
    (void)env;
    (void)thiz;
    atomic_store_explicit(&g_rec_active, false, memory_order_release);
    LOGI("simhub call recording tap stopped");
}

JNIEXPORT jint JNICALL
Java_local_simhub_phone_sip_BaresipNative_nativeDrainRecordingStereo(
    JNIEnv *env,
    jobject thiz,
    jshortArray jOutStereo,
    jint targetSampleRate,
    jboolean jFlush
) {
    (void)thiz;
    if (!jOutStereo || targetSampleRate <= 0) return 0;
    jsize out_len = (*env)->GetArrayLength(env, jOutStereo);
    uint32_t max_frames = (uint32_t)(out_len / 2);
    if (max_frames == 0) return 0;
    if (max_frames > 4096u) max_frames = 4096u;

    uint32_t tx_srate = atomic_load_explicit(&g_rec_tx.srate, memory_order_relaxed);
    uint32_t rx_srate = atomic_load_explicit(&g_rec_rx.srate, memory_order_relaxed);
    if (tx_srate == 0) tx_srate = (uint32_t)targetSampleRate;
    if (rx_srate == 0) rx_srate = (uint32_t)targetSampleRate;

    uint32_t tx_avail_out = (uint32_t)(((uint64_t)rec_ring_avail(&g_rec_tx) * (uint64_t)targetSampleRate) / tx_srate);
    uint32_t rx_avail_out = (uint32_t)(((uint64_t)rec_ring_avail(&g_rec_rx) * (uint64_t)targetSampleRate) / rx_srate);

    bool flush = (jFlush == JNI_TRUE);
    uint32_t chunk_frames = (uint32_t)(targetSampleRate / 50); /* 20 ms = 960 frames @ 48k */
    if (chunk_frames > max_frames) chunk_frames = max_frames;

    uint32_t frames = 0;
    if (flush) {
        frames = tx_avail_out > rx_avail_out ? tx_avail_out : rx_avail_out;
        if (frames > max_frames) frames = max_frames;
    } else if (tx_avail_out >= chunk_frames && rx_avail_out >= chunk_frames) {
        /* Both TX and RX ready: drain lockstep chunk. */
        frames = tx_avail_out < rx_avail_out ? tx_avail_out : rx_avail_out;
        if (frames > max_frames) frames = max_frames;
    } else if (tx_avail_out >= chunk_frames * 3u || rx_avail_out >= chunk_frames * 3u) {
        /* One side is muted/silent (>= 60 ms lead): drain one 20 ms chunk padding silent side. */
        frames = chunk_frames;
    } else {
        return 0;
    }

    if (frames == 0) return 0;

    int16_t tx_tmp[4096];
    int16_t rx_tmp[4096];
    int16_t stereo_tmp[8192];

    uint32_t tx_got = rec_ring_pop_resampled(&g_rec_tx, tx_tmp, frames, (uint32_t)targetSampleRate);
    uint32_t rx_got = rec_ring_pop_resampled(&g_rec_rx, rx_tmp, frames, (uint32_t)targetSampleRate);
    uint32_t actual = tx_got > rx_got ? tx_got : rx_got;
    if (actual == 0) return 0;

    for (uint32_t i = 0; i < actual; i++) {
        stereo_tmp[i * 2] = (i < tx_got) ? tx_tmp[i] : 0;      /* Left  = Local TX */
        stereo_tmp[i * 2 + 1] = (i < rx_got) ? rx_tmp[i] : 0;  /* Right = Remote RX */
    }
    (*env)->SetShortArrayRegion(env, jOutStereo, 0, (jsize)(actual * 2), stereo_tmp);
    return (jint)actual;
}
