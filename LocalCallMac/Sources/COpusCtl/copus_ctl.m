#include "copus_ctl.h"
#import <YbridOpus/opus.h>

#include <errno.h>
#include <execinfo.h>
#include <fcntl.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

// MARK: - libopus C Wrapper

void *lc_opus_encoder_create(int32_t sample_rate, int32_t channels, int32_t bitrate_bps, int32_t loss_perc) {
    int err = 0;
    OpusEncoder *enc = opus_encoder_create(sample_rate, channels, OPUS_APPLICATION_VOIP, &err);
    if (!enc || err != OPUS_OK) {
        if (enc) opus_encoder_destroy(enc);
        return NULL;
    }
    opus_encoder_ctl(enc, OPUS_SET_BITRATE(bitrate_bps));
    opus_encoder_ctl(enc, OPUS_SET_VBR(1));
    opus_encoder_ctl(enc, OPUS_SET_INBAND_FEC(1));
    opus_encoder_ctl(enc, OPUS_SET_DTX(0));
    opus_encoder_ctl(enc, OPUS_SET_COMPLEXITY(5));
    opus_encoder_ctl(enc, OPUS_SET_SIGNAL(OPUS_SIGNAL_VOICE));
    opus_encoder_ctl(enc, OPUS_SET_PACKET_LOSS_PERC(loss_perc));
    return (void *)enc;
}

void lc_opus_encoder_destroy(void *enc) {
    if (enc) opus_encoder_destroy((OpusEncoder *)enc);
}

int32_t lc_opus_encoder_set_bitrate(void *enc, int32_t bitrate_bps) {
    return enc ? opus_encoder_ctl((OpusEncoder *)enc, OPUS_SET_BITRATE(bitrate_bps)) : OPUS_BAD_ARG;
}

int32_t lc_opus_encoder_set_packet_loss(void *enc, int32_t loss_perc) {
    return enc ? opus_encoder_ctl((OpusEncoder *)enc, OPUS_SET_PACKET_LOSS_PERC(loss_perc)) : OPUS_BAD_ARG;
}

int32_t lc_opus_encode(void *enc, const int16_t *pcm, int32_t frame_size, uint8_t *out_data, int32_t max_data_bytes) {
    if (!enc || !pcm || !out_data || frame_size <= 0 || max_data_bytes <= 0) return OPUS_BAD_ARG;
    return opus_encode((OpusEncoder *)enc, pcm, frame_size, out_data, max_data_bytes);
}

void *lc_opus_decoder_create(int32_t sample_rate, int32_t channels) {
    int err = 0;
    OpusDecoder *dec = opus_decoder_create(sample_rate, channels, &err);
    if (!dec || err != OPUS_OK) {
        if (dec) opus_decoder_destroy(dec);
        return NULL;
    }
    return (void *)dec;
}

void lc_opus_decoder_destroy(void *dec) {
    if (dec) opus_decoder_destroy((OpusDecoder *)dec);
}

int32_t lc_opus_decode(void *dec, const uint8_t *data, int32_t len, int16_t *pcm, int32_t frame_size, int32_t decode_fec) {
    if (!dec || !pcm || frame_size <= 0) return OPUS_BAD_ARG;
    return opus_decode((OpusDecoder *)dec, data, len, pcm, frame_size, decode_fec);
}

int32_t lc_opus_packet_get_nb_samples(const uint8_t *packet, int32_t len, int32_t sample_rate) {
    if (!packet || len <= 0 || sample_rate <= 0) return OPUS_BAD_ARG;
    return opus_packet_get_nb_samples(packet, len, sample_rate);
}

const char *lc_opus_version(void) {
    return opus_get_version_string();
}

// MARK: - SPSC Ring Buffers (Lock-Free / Real-Time Audio Thread Safe)

struct lc_spsc_float_ring {
    float *buffer;
    uint32_t capacity;
    uint32_t mask;
    _Atomic uint32_t head;
    _Atomic uint32_t tail;
};

struct lc_spsc_int16_ring {
    int16_t *buffer;
    uint32_t capacity;
    uint32_t mask;
    _Atomic uint32_t head;
    _Atomic uint32_t tail;
};

static uint32_t normalize_pow2(int32_t cap) {
    uint32_t v = cap < 64 ? 64u : (uint32_t)cap;
    uint32_t p = 1u;
    while (p < v && p < (1u << 22)) {
        p <<= 1;
    }
    return p;
}

lc_spsc_float_ring_t *lc_spsc_float_create(int32_t capacity_power_of_two) {
    uint32_t cap = normalize_pow2(capacity_power_of_two);
    lc_spsc_float_ring_t *r = (lc_spsc_float_ring_t *)calloc(1, sizeof(lc_spsc_float_ring_t));
    if (!r) return NULL;
    r->buffer = (float *)calloc(cap, sizeof(float));
    if (!r->buffer) {
        free(r);
        return NULL;
    }
    r->capacity = cap;
    r->mask = cap - 1u;
    atomic_init(&r->head, 0u);
    atomic_init(&r->tail, 0u);
    return r;
}

void lc_spsc_float_destroy(lc_spsc_float_ring_t *ring) {
    if (!ring) return;
    free(ring->buffer);
    free(ring);
}

void lc_spsc_float_reset(lc_spsc_float_ring_t *ring) {
    if (!ring) return;
    atomic_store_explicit(&ring->head, 0u, memory_order_release);
    atomic_store_explicit(&ring->tail, 0u, memory_order_release);
}

int32_t lc_spsc_float_available_read(const lc_spsc_float_ring_t *ring) {
    if (!ring) return 0;
    uint32_t head = atomic_load_explicit(&ring->head, memory_order_acquire);
    uint32_t tail = atomic_load_explicit(&ring->tail, memory_order_acquire);
    return (int32_t)(head - tail);
}

int32_t lc_spsc_float_available_write(const lc_spsc_float_ring_t *ring) {
    if (!ring) return 0;
    uint32_t head = atomic_load_explicit(&ring->head, memory_order_acquire);
    uint32_t tail = atomic_load_explicit(&ring->tail, memory_order_acquire);
    uint32_t used = head - tail;
    if (used >= ring->capacity) return 0;
    return (int32_t)(ring->capacity - used);
}

int32_t lc_spsc_float_push(lc_spsc_float_ring_t *ring, const float *src, int32_t count) {
    if (!ring || !src || count <= 0) return 0;
    uint32_t head = atomic_load_explicit(&ring->head, memory_order_relaxed);
    uint32_t tail = atomic_load_explicit(&ring->tail, memory_order_acquire);
    uint32_t used = head - tail;
    uint32_t avail = (used < ring->capacity) ? (ring->capacity - used) : 0u;
    uint32_t to_write = ((uint32_t)count < avail) ? (uint32_t)count : avail;
    if (to_write == 0u) return 0;

    uint32_t idx = head & ring->mask;
    uint32_t first = ring->capacity - idx;
    if (first > to_write) first = to_write;
    memcpy(ring->buffer + idx, src, first * sizeof(float));
    if (to_write > first) {
        memcpy(ring->buffer, src + first, (to_write - first) * sizeof(float));
    }
    atomic_store_explicit(&ring->head, head + to_write, memory_order_release);
    return (int32_t)to_write;
}

int32_t lc_spsc_float_pop(lc_spsc_float_ring_t *ring, float *dst, int32_t count) {
    if (!ring || !dst || count <= 0) return 0;
    uint32_t head = atomic_load_explicit(&ring->head, memory_order_acquire);
    uint32_t tail = atomic_load_explicit(&ring->tail, memory_order_relaxed);
    uint32_t avail = head - tail;
    uint32_t to_read = ((uint32_t)count < avail) ? (uint32_t)count : avail;
    if (to_read == 0u) return 0;

    uint32_t idx = tail & ring->mask;
    uint32_t first = ring->capacity - idx;
    if (first > to_read) first = to_read;
    memcpy(dst, ring->buffer + idx, first * sizeof(float));
    if (to_read > first) {
        memcpy(dst + first, ring->buffer, (to_read - first) * sizeof(float));
    }
    atomic_store_explicit(&ring->tail, tail + to_read, memory_order_release);
    return (int32_t)to_read;
}

lc_spsc_int16_ring_t *lc_spsc_int16_create(int32_t capacity_power_of_two) {
    uint32_t cap = normalize_pow2(capacity_power_of_two);
    lc_spsc_int16_ring_t *r = (lc_spsc_int16_ring_t *)calloc(1, sizeof(lc_spsc_int16_ring_t));
    if (!r) return NULL;
    r->buffer = (int16_t *)calloc(cap, sizeof(int16_t));
    if (!r->buffer) {
        free(r);
        return NULL;
    }
    r->capacity = cap;
    r->mask = cap - 1u;
    atomic_init(&r->head, 0u);
    atomic_init(&r->tail, 0u);
    return r;
}

void lc_spsc_int16_destroy(lc_spsc_int16_ring_t *ring) {
    if (!ring) return;
    free(ring->buffer);
    free(ring);
}

void lc_spsc_int16_reset(lc_spsc_int16_ring_t *ring) {
    if (!ring) return;
    atomic_store_explicit(&ring->head, 0u, memory_order_release);
    atomic_store_explicit(&ring->tail, 0u, memory_order_release);
}

int32_t lc_spsc_int16_available_read(const lc_spsc_int16_ring_t *ring) {
    if (!ring) return 0;
    uint32_t head = atomic_load_explicit(&ring->head, memory_order_acquire);
    uint32_t tail = atomic_load_explicit(&ring->tail, memory_order_acquire);
    return (int32_t)(head - tail);
}

int32_t lc_spsc_int16_push(lc_spsc_int16_ring_t *ring, const int16_t *src, int32_t count) {
    if (!ring || !src || count <= 0) return 0;
    uint32_t head = atomic_load_explicit(&ring->head, memory_order_relaxed);
    uint32_t tail = atomic_load_explicit(&ring->tail, memory_order_acquire);
    uint32_t used = head - tail;
    uint32_t avail = (used < ring->capacity) ? (ring->capacity - used) : 0u;
    uint32_t to_write = ((uint32_t)count < avail) ? (uint32_t)count : avail;
    if (to_write == 0u) return 0;

    uint32_t idx = head & ring->mask;
    uint32_t first = ring->capacity - idx;
    if (first > to_write) first = to_write;
    memcpy(ring->buffer + idx, src, first * sizeof(int16_t));
    if (to_write > first) {
        memcpy(ring->buffer, src + first, (to_write - first) * sizeof(int16_t));
    }
    atomic_store_explicit(&ring->head, head + to_write, memory_order_release);
    return (int32_t)to_write;
}

int32_t lc_spsc_int16_pop(lc_spsc_int16_ring_t *ring, int16_t *dst, int32_t count) {
    if (!ring || !dst || count <= 0) return 0;
    uint32_t head = atomic_load_explicit(&ring->head, memory_order_acquire);
    uint32_t tail = atomic_load_explicit(&ring->tail, memory_order_relaxed);
    uint32_t avail = head - tail;
    uint32_t to_read = ((uint32_t)count < avail) ? (uint32_t)count : avail;
    if (to_read == 0u) return 0;

    uint32_t idx = tail & ring->mask;
    uint32_t first = ring->capacity - idx;
    if (first > to_read) first = to_read;
    memcpy(dst, ring->buffer + idx, first * sizeof(int16_t));
    if (to_read > first) {
        memcpy(dst + first, ring->buffer, (to_read - first) * sizeof(int16_t));
    }
    atomic_store_explicit(&ring->tail, tail + to_read, memory_order_release);
    return (int32_t)to_read;
}

// MARK: - Async-Signal-Safe Fatal Signal Crash Logger

static char g_crash_log_path[1024] = {0};

static const char *signal_name_for_code(int sig) {
    switch (sig) {
        case SIGSEGV: return "SIGSEGV";
        case SIGABRT: return "SIGABRT";
        case SIGILL:  return "SIGILL";
        case SIGBUS:  return "SIGBUS";
        default:      return "UNKNOWN";
    }
}

static void write_str_fd(int fd, const char *s) {
    if (fd < 0 || !s) return;
    size_t len = strlen(s);
    while (len > 0) {
        ssize_t written = write(fd, s, len);
        if (written <= 0) break;
        s += written;
        len -= (size_t)written;
    }
}

static void lc_signal_handler(int sig) {
    if (g_crash_log_path[0] != '\0') {
        int fd = open(g_crash_log_path, O_WRONLY | O_CREAT | O_APPEND, 0644);
        if (fd >= 0) {
            write_str_fd(fd, "\n=== FATAL SIGNAL CRASH: ");
            write_str_fd(fd, signal_name_for_code(sig));
            write_str_fd(fd, " ===\n");
            void *frames[64];
            int count = backtrace(frames, 64);
            if (count > 0) {
                backtrace_symbols_fd(frames, count, fd);
            }
            write_str_fd(fd, "=== END CRASH BACKTRACE ===\n");
            close(fd);
        }
    }
    signal(sig, SIG_DFL);
    raise(sig);
}

void lc_install_signal_handlers(const char *crash_log_path) {
    if (crash_log_path) {
        strlcpy(g_crash_log_path, crash_log_path, sizeof(g_crash_log_path));
    }
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = lc_signal_handler;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = SA_RESETHAND;

    sigaction(SIGSEGV, &sa, NULL);
    sigaction(SIGABRT, &sa, NULL);
    sigaction(SIGILL, &sa, NULL);
    sigaction(SIGBUS, &sa, NULL);
}
