#pragma once
#ifdef ESP_PLATFORM
#include "sdkconfig.h"
#endif

#ifdef CONFIG_ROBBY_TRACE
#include <stdint.h>

#ifdef CONFIG_ROBBY_RFCOMM_LAB
#define ROBBY_RF_LAB_TAGS(X) X(acl_wake, 1) X(rf_run, 6) X(rf_tx, 7) X(rf_rx, 7) X(rf_rtt, 6) X(rf_sco, 4)
#else
#define ROBBY_RF_LAB_TAGS(X)
#endif

#define ROBBY_TRACE_TAGS(X) \
    X(hfp, 3) X(spp_open, 2) X(spp_close, 2) X(channel_open, 0) X(channel_setup, 1) \
    X(channel_handshake, 0) X(channel_ready, 0) X(channel_close, 1) X(call_link_lost, 1) \
    X(auto_hangup, 3) X(hangup_denied, 1) X(ota_status, 3) X(ota_io, 3) X(ota_sel, 1) \
    X(ota_boot, 2) X(ota_recovery, 1) X(ota_restart, 2) X(ota_queue, 1) \
    X(cind, 4) X(ccwa, 0) X(btrh, 1) X(ring, 0) X(clip, 0) X(clcc, 4) \
    X(at_response, 2) X(sco, 2) X(policy, 3) X(op, 2) X(op_expired, 3) \
    X(cmd, 3) X(reply, 2) X(fault, 1) X(drop_hfp, 1) X(drop_spp, 1) \
    X(reverse_state, 2) X(reverse_repair, 1) \
    X(audio_stats, 7) X(audio_peak, 2) X(audio_rtt, 4) X(audio_playout, 4) X(lost, 1) X(acl_mode, 2) \
    ROBBY_RF_LAB_TAGS(X)

#define TRACE_ENUM(name, fields) TRACE_##name,
enum trace_tag { ROBBY_TRACE_TAGS(TRACE_ENUM) };
#undef TRACE_ENUM

typedef struct { int64_t n[7]; } trace_values_t;
void trace_push(enum trace_tag tag, trace_values_t values);
void trace_start(void);
#define TRACE(tag, ...) trace_push(TRACE_##tag, (trace_values_t){{__VA_ARGS__}})
#define TRACE_EVENT(tag) TRACE(tag, 0)
#else
#define TRACE(...) ((void)0)
#define TRACE_EVENT(...) ((void)0)
#define trace_start() ((void)0)
#endif
