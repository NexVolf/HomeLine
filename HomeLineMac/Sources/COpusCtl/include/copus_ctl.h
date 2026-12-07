#ifndef COPUS_CTL_H
#define COPUS_CTL_H

#include <stdbool.h>
#include <stdint.h>

// MARK: - libopus C Wrapper (avoids Swift variadic C macro limitations)

void * _Nullable lc_opus_encoder_create(int32_t sample_rate, int32_t channels, int32_t bitrate_bps, int32_t loss_perc);
void lc_opus_encoder_destroy(void * _Nullable enc);
int32_t lc_opus_encoder_set_bitrate(void * _Nullable enc, int32_t bitrate_bps);
int32_t lc_opus_encoder_set_packet_loss(void * _Nullable enc, int32_t loss_perc);
int32_t lc_opus_encode(void * _Nullable enc, const int16_t * _Nonnull pcm, int32_t frame_size, uint8_t * _Nonnull out_data, int32_t max_data_bytes);

void * _Nullable lc_opus_decoder_create(int32_t sample_rate, int32_t channels);
void lc_opus_decoder_destroy(void * _Nullable dec);
int32_t lc_opus_decode(void * _Nullable dec, const uint8_t * _Nullable data, int32_t len, int16_t * _Nonnull pcm, int32_t frame_size, int32_t decode_fec);
int32_t lc_opus_packet_get_nb_samples(const uint8_t * _Nonnull packet, int32_t len, int32_t sample_rate);
const char * _Nonnull lc_opus_version(void);

// MARK: - Wait-Free Single-Producer Single-Consumer (SPSC) Ring Buffers (C11 atomics)

typedef struct lc_spsc_float_ring lc_spsc_float_ring_t;
typedef struct lc_spsc_int16_ring lc_spsc_int16_ring_t;

lc_spsc_float_ring_t * _Nullable lc_spsc_float_create(int32_t capacity_power_of_two);
void lc_spsc_float_destroy(lc_spsc_float_ring_t * _Nullable ring);
void lc_spsc_float_reset(lc_spsc_float_ring_t * _Nullable ring);
int32_t lc_spsc_float_available_read(const lc_spsc_float_ring_t * _Nullable ring);
int32_t lc_spsc_float_available_write(const lc_spsc_float_ring_t * _Nullable ring);
int32_t lc_spsc_float_push(lc_spsc_float_ring_t * _Nullable ring, const float * _Nonnull src, int32_t count);
int32_t lc_spsc_float_pop(lc_spsc_float_ring_t * _Nullable ring, float * _Nonnull dst, int32_t count);

lc_spsc_int16_ring_t * _Nullable lc_spsc_int16_create(int32_t capacity_power_of_two);
void lc_spsc_int16_destroy(lc_spsc_int16_ring_t * _Nullable ring);
void lc_spsc_int16_reset(lc_spsc_int16_ring_t * _Nullable ring);
int32_t lc_spsc_int16_available_read(const lc_spsc_int16_ring_t * _Nullable ring);
int32_t lc_spsc_int16_push(lc_spsc_int16_ring_t * _Nullable ring, const int16_t * _Nonnull src, int32_t count);
int32_t lc_spsc_int16_pop(lc_spsc_int16_ring_t * _Nullable ring, int16_t * _Nonnull dst, int32_t count);

// MARK: - Signal-Safe Crash Backtrace Installer

void lc_install_signal_handlers(const char * _Nonnull crash_log_path);

#endif
