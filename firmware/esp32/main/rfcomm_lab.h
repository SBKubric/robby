#pragma once
#include "rec.h"

#define RF_MAX_RECORD 980
#define RF_MIN_RECORD 40
#define RF_KEEP_ACTIVE 1
#define RF_QD_CAP 3032 // At most 3000 scheduled frames/30 s plus 16 outstanding.
enum { RF_RUN=0x71, RF_ACK, RF_DATA, RF_STOP, RF_STATE, RF_STATS, RF_ECHO };

typedef struct { uint16_t run, period, a_size, m_size; uint8_t mode, window, flags; } rf_params_t;
typedef struct { uint32_t n, hist[201]; } rf_hist_t;
typedef struct { uint32_t at; int32_t lag; } rf_lag_t;
typedef struct {
    rf_params_t p;
    uint32_t start, next_slot, sent_at, echo_at;
    uint32_t tx_seq, tx_acked, rx_next, rx_echo_t, rx_echo_at, rx_echoed, rtt_acked;
    uint32_t skip_win, skip_busy, inflight_max, write_max, write_fail;
    uint32_t records, bytes, bad, last_rx, gap_max, rtt_max, lag_ref;
    rf_hist_t rtt, qd;
    uint16_t lag_head, lag_n;
    rf_lag_t lag[RF_QD_CAP];
} rf_run_t;

bool rf_record_size(uint8_t type, uint16_t len);
bool rf_params_read(const uint8_t *body, rf_params_t *p);
void rf_begin(rf_run_t *r, const rf_params_t *p, uint32_t now);
bool rf_slot(rf_run_t *r, uint32_t now, bool busy);
bool rf_echo_due(const rf_run_t *r, uint32_t now);
void rf_sent(rf_run_t *r, uint8_t type, uint32_t now);
bool rf_rx(rf_run_t *r, uint8_t type, const uint8_t *body, uint16_t len, uint32_t now);
unsigned rf_percentile(const rf_hist_t *hist, unsigned p);
size_t rf_ack(uint8_t *out, uint16_t run, uint8_t status, bool sco, uint16_t len, uint8_t mode);
size_t rf_data(uint8_t *out, const rf_run_t *r, uint32_t now);
size_t rf_echo(uint8_t *out, const rf_run_t *r);
size_t rf_stats(uint8_t *out, const rf_run_t *r, uint32_t now, uint32_t sco_rx, uint32_t sco_tx);

typedef struct { bool sco; uint8_t acl_mode; uint16_t acl_interval, sco_pkt_len; } rf_link_state_t;
#if defined(ESP_PLATFORM) || defined(RF_HOST_TRANSPORT)
#include "esp_spp_api.h"
void rf_lab_init(void);
void rf_lab_step(void);
void rf_lab_spp_event(esp_spp_cb_event_t event, const esp_spp_cb_param_t *p);
void rf_lab_state_changed(rf_link_state_t state);
// Radio owner gate; only the lab worker attaches or detaches an SPP handle.
bool radio_rf_attach(uint32_t handle, const uint8_t *peer, rf_link_state_t *state);
bool radio_rf_attached(uint32_t handle);
void radio_rf_detach(uint32_t handle, bool failed);
void radio_rf_keep_active(uint32_t handle, bool enabled);
#endif
