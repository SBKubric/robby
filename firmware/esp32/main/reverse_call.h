#pragma once
#include "wire.h"

#define REVERSE_ANSWER_MS UINT64_C(60000)

enum reverse_phase { REV_STARTED=1, REV_OWNED=2, REV_ANSWERED=4, REV_END=5, REV_REFUSED=127 };
enum reverse_end { REV_NORMAL, REV_CANCELLED, REV_BUSY, REV_NO_ANSWER, REV_UNAVAILABLE,
    REV_LIMIT, REV_UNPROVED, REV_SCO_LOST, REV_UNCONFIRMED, REV_NO_SCO };
enum reverse_at { REV_AT_NONE, REV_AT_PREFLIGHT, REV_AT_DIAL, REV_AT_PROOF, REV_AT_ACTIVE,
    REV_AT_END_CHECK, REV_AT_CHUP, REV_AT_DRAIN };
typedef struct {
    bool wire, slc, idle_ok, ota, sco, sco_busy;
    int call, setup, held;
    uint64_t generation, veto; // Call episode (idle, held, a new SLC change it; SCO and callsetup 2→3 do not) and irreversible ambiguity.
} reverse_line_t;
typedef struct {
    bool (*query)(void);
    bool (*dial)(const char *);
    bool (*chup)(void);
    void (*audio)(void);
    void (*mute)(void);
    uint32_t (*token)(void);
    void (*status)(uint64_t,unsigned,unsigned,uint32_t);
    void (*reply)(uint64_t,uint32_t,bool);
    void (*desync)(void);
} reverse_ops_t;
typedef struct {
    uint64_t high_sid,sid,at0,at_by,step_by,generation,veto,gap_by,first_sco_by,sco_by;
    uint32_t token;
    int idx,row_idx,row_status;
    unsigned rows,reason,stop_code;
    enum reverse_at at, retry_probe;
    bool started,seen_out,atd_done,atd_ok,late_hold,owned,active,answered,stop,phone,terminal;
    bool saw_sco,wait_idle,retry,retry_active,ended,row_match,sco_was,idle_before_sco,no_sco_stop;
    unsigned audio_frames;
    char number[17];
} reverse_t;
static inline bool reverse_busy(const reverse_t *r) { return r->sid || r->at; }
static inline bool reverse_media(const reverse_t *r) { return r->answered && !r->stop && !r->terminal; }
bool reverse_dial(reverse_t *,const reverse_line_t *,const reverse_ops_t *,uint64_t,const uint8_t *,size_t,uint64_t);
bool reverse_cancel(reverse_t *,const reverse_line_t *,const reverse_ops_t *,uint64_t,uint64_t);
bool reverse_hangup(reverse_t *,const reverse_line_t *,const reverse_ops_t *,uint64_t,uint32_t,uint64_t);
void reverse_row(reverse_t *,int,bool,bool,int,const char *);
void reverse_result(reverse_t *,const reverse_line_t *,const reverse_ops_t *,unsigned,uint64_t);
void reverse_step(reverse_t *,const reverse_line_t *,const reverse_ops_t *,uint64_t);
