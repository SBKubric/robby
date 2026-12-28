#include "reverse_call.h"
#include <string.h>
#include "mbedtls/platform_util.h"

#define AT_MS 1800u
#define ATD_TIMEOUT_SIGNATURE_MS 9000u
#define ATD_MS 11000u
#define PROOF_MS 13000u
#define LATE_MS 14000u
#define GAP_MS 150u
#define SCO_FIRST_MS 4000u
#define SCO_LOST_MS 1000u

enum progress { IDLE, DIALING, ACTIVE, TRANSITION, OTHER };
static enum progress progress(const reverse_line_t *l)
{
    if (l->held!=0) return OTHER;
    if (l->call==0 && l->setup==0) return IDLE;
    if (l->setup==2 || l->setup==3) return l->call==0 ? DIALING : l->call==1 ? TRANSITION : OTHER;
    return l->call==1 && l->setup==0 ? ACTIVE : OTHER;
}
static bool canonical(const uint8_t *p,size_t n)
{
    if(n<9 || n>16 || p[0]!='+' || p[1]<'1' || p[1]>'9') return false;
    for(size_t i=2;i<n;++i) if(p[i]<'0' || p[i]>'9') return false;
    return true;
}
static bool matches(const char *p,const char *expected)
{
    if(!p) return false;
    char normalized[17];
    size_t i=0,n=0;
    bool ok=false;
    for(;i<=64 && p[i];++i) {
        char c=p[i];
        if(c==' ' || c=='-' || c=='(' || c==')') continue;
        if(n==16) goto done;
        normalized[n++]=c;
    }
    if(i>64) goto done;
    if(n==11 && normalized[0]=='8') {
        memmove(normalized+2,normalized+1,10);
        normalized[0]='+'; normalized[1]='7'; ++n;
    }
    ok=canonical((const uint8_t *)normalized,n) && strlen(expected)==n && !memcmp(normalized,expected,n);
done:
    mbedtls_platform_zeroize(normalized,sizeof normalized);
    return ok;
}
static void reset(reverse_t *r)
{
    uint64_t high=r->high_sid;
    mbedtls_platform_zeroize(r,sizeof *r);
    r->high_sid=high;
}
static void status(reverse_t *r,const reverse_line_t *l,const reverse_ops_t *o,unsigned p,unsigned c)
{ if(l->wire) o->status(r->sid,p,c,r->token); }
static void terminal(reverse_t *r,const reverse_line_t *l,const reverse_ops_t *o,unsigned p,unsigned c)
{
    if(!r->terminal) {
        o->mute();
        if(r->phone && l->wire) o->reply(r->sid,r->token,false);
        status(r,l,o,p,c);
        r->phone=false; r->terminal=true; r->audio_frames=0;
        mbedtls_platform_zeroize(r->number,sizeof r->number);
    }
    if(!r->at && !r->late_hold) reset(r);
}
static void drain(reverse_t *r)
{
    if(r->at && r->at!=REV_AT_DRAIN) {
        if(r->at==REV_AT_DIAL) r->late_hold=true;
        r->at_by=r->at==REV_AT_DIAL ? r->at0+LATE_MS : r->at_by+AT_MS;
        r->at=REV_AT_DRAIN;
    }
}
static void fail(reverse_t *r,const reverse_line_t *l,const reverse_ops_t *o,unsigned c)
{
    drain(r);
    terminal(r,l,o,REV_END,c);
}
static void stop(reverse_t *r,const reverse_ops_t *o,unsigned code)
{
    if(!r->stop) { r->stop=true; r->stop_code=code; o->mute(); }
}
static bool clcc(reverse_t *r,const reverse_line_t *l,const reverse_ops_t *o,enum reverse_at at,uint64_t by)
{
    if(!o->query()) return false;
    r->rows=0; r->row_match=false; r->generation=l->generation;
    r->at=at; r->at_by=by;
    return true;
}
static void probe(reverse_t *r,const reverse_line_t *l,const reverse_ops_t *o,enum reverse_at at,uint64_t now)
{
    uint64_t by=now+AT_MS;
    if(at==REV_AT_PROOF) by=r->at0+LATE_MS;
    r->step_by=by; r->retry=false;
    if(!clcc(r,l,o,at,by)) fail(r,l,o,at==REV_AT_END_CHECK ? REV_UNCONFIRMED : REV_UNPROVED);
}

bool reverse_dial(reverse_t *r,const reverse_line_t *l,const reverse_ops_t *o,uint64_t sid,const uint8_t *p,size_t n,uint64_t now)
{
    if(!wire_outgoing_sid(sid) || sid<=r->high_sid || (!r->high_sid && sid!=(WIRE_OUT_SID|1))) return false;
    r->high_sid=sid;
    unsigned refused=l->ota ? 2 : reverse_busy(r) || !l->wire || !l->slc || !l->idle_ok ? 1 : !canonical(p,n) ? 3 : 0;
    if(refused) { if(l->wire) o->status(sid,REV_REFUSED,refused,0); return true; }
    r->sid=sid; r->veto=l->veto; r->reason=REV_UNAVAILABLE;
    memcpy(r->number,p,n);
    if(!clcc(r,l,o,REV_AT_PREFLIGHT,now+AT_MS)) terminal(r,l,o,REV_REFUSED,4);
    return true;
}
bool reverse_cancel(reverse_t *r,const reverse_line_t *l,const reverse_ops_t *o,uint64_t sid,uint64_t now)
{
    if(!wire_outgoing_sid(sid) || sid>r->high_sid) return false;
    if(sid==r->sid && !r->terminal && !r->stop) {
        stop(r,o,REV_CANCELLED);
        if(!r->started) {
            drain(r);
            terminal(r,l,o,REV_END,REV_CANCELLED);
        } else reverse_step(r,l,o,now);
    }
    return true;
}
bool reverse_hangup(reverse_t *r,const reverse_line_t *l,const reverse_ops_t *o,uint64_t sid,uint32_t token,uint64_t now)
{
    if(!l->wire || !r->owned || r->stop || r->terminal || sid!=r->sid || !token || token!=r->token) return false;
    r->phone=true;
    stop(r,o,REV_CANCELLED);
    reverse_step(r,l,o,now);
    return true;
}
void reverse_row(reverse_t *r,int idx,bool outgoing,bool single,int status,const char *number)
{
    if(r->at<REV_AT_PREFLIGHT || r->at==REV_AT_DIAL || r->at>=REV_AT_CHUP) return;
    if(r->rows<3) ++r->rows;
    if(r->rows!=1 || r->at==REV_AT_PREFLIGHT) return;
    r->row_idx=idx; r->row_status=status;
    r->row_match=idx>0 && outgoing && single && (!r->idx || idx==r->idx) && matches(number,r->number);
}
static void ended(reverse_t *r,const reverse_line_t *l,const reverse_ops_t *o)
{
    unsigned c=r->answered ? REV_NORMAL : r->reason;
    if(r->stop) c=r->stop_code;
    if(r->wait_idle && r->no_sco_stop && c!=REV_LIMIT) c=REV_NO_SCO;
    if(r->stop && !r->wait_idle && r->stop_code==REV_LIMIT) c=REV_UNCONFIRMED;
    fail(r,l,o,c);
}
static unsigned no_proof_end(const reverse_t *r)
{
    return r->stop_code==REV_CANCELLED ? REV_UNCONFIRMED : r->stop_code;
}

static bool observed_sco(reverse_t *r,const reverse_line_t *l,const reverse_ops_t *o,uint64_t now)
{
    if(r->sco_by && now>=r->sco_by) {
        fail(r,l,o,REV_SCO_LOST);
        return false;
    }
    if(l->sco) { r->saw_sco=true; r->sco_by=0; }
    else if(r->sco_was) { r->sco_by=now+SCO_LOST_MS; o->mute(); }
    r->sco_was=l->sco;
    return true;
}
static bool can_clear(const reverse_t *r,const reverse_line_t *l,enum progress p,uint64_t now)
{
    if(!r->owned || !r->stop || r->wait_idle || r->sco_by || l->held || l->veto!=r->veto || !l->slc ||
       (r->phone && !l->wire) || r->gap_by || (r->saw_sco && !l->sco)) return false;
    return p==DIALING ? !r->active : p==ACTIVE && r->active &&
        (l->sco || (!r->saw_sco && now>=r->first_sco_by));
}

void reverse_step(reverse_t *r,const reverse_line_t *l,const reverse_ops_t *o,uint64_t now)
{
    if(!reverse_busy(r)) return;
    if(!l->slc) { o->mute(); reset(r); return; }
    if(r->at==REV_AT_DRAIN) {
        if(now>=r->at_by) { r->at=REV_AT_NONE; o->desync(); }
        else return;
    }
    if(r->terminal) {
        if(!r->at && (!r->late_hold || now>=r->at0+LATE_MS)) reset(r);
        return;
    }
    if(!l->wire && !r->stop) stop(r,o,REV_CANCELLED);
    if(!l->wire) r->phone=false;
    if(!r->started) {
        if(r->stop || !l->idle_ok || l->generation!=r->generation || l->veto!=r->veto || now>=r->at_by) {
            drain(r); terminal(r,l,o,r->stop ? REV_END : REV_REFUSED,r->stop ? REV_CANCELLED : 4);
        }
        return;
    }
    enum progress p=progress(l);
    if(l->veto!=r->veto || p==OTHER || (r->gap_by && p==DIALING) ||
       (r->active && (p==DIALING || p==TRANSITION))) {
        fail(r,l,o,REV_UNPROVED); return;
    }
    if(r->at==REV_AT_CHUP || r->wait_idle) {
        if(p==IDLE) {
            if(!r->gap_by) r->gap_by=now+GAP_MS;
            if(r->active || now>=r->gap_by) r->ended=true;
        } else { r->gap_by=0; r->ended=false; }
        if(r->wait_idle && r->ended) { ended(r,l,o); return; }
        if(now>=r->at_by) { fail(r,l,o,REV_UNCONFIRMED); return; }
        if(r->ended) return; // Hold the original CHUP terminal so ACK/ERROR precedes END.
        (void)observed_sco(r,l,o,now);
        return;
    }
    if(p==IDLE && r->active) {
        if(r->sco_by && now>=r->sco_by) fail(r,l,o,REV_SCO_LOST);
        else ended(r,l,o);
        return;
    }
    if(r->seen_out && (p==IDLE || p==TRANSITION) && !r->gap_by) r->gap_by=now+GAP_MS;
    if(p==IDLE && r->sco_by && now<r->sco_by) r->idle_before_sco=true;
    if(r->gap_by && now>=r->gap_by) {
        if(p==IDLE && (!r->sco_by || r->idle_before_sco)) ended(r,l,o);
        else fail(r,l,o,r->sco_by && now>=r->sco_by ? REV_SCO_LOST : REV_UNPROVED);
        return;
    }
    if(r->active && !r->saw_sco && now>=r->first_sco_by) {
        stop(r,o,REV_NORMAL);
        r->no_sco_stop=true;
    }
    if(!(p==IDLE && r->gap_by && r->idle_before_sco) && !observed_sco(r,l,o,now)) return;
    if(p==DIALING || p==ACTIVE) { r->gap_by=0; r->idle_before_sco=false; }
    if(p==DIALING || p==TRANSITION) r->seen_out=true;
    if(!r->active && now>=r->at0+REVERSE_ANSWER_MS) stop(r,o,REV_LIMIT);
    if(!r->owned && now>=r->at0+PROOF_MS) stop(r,o,r->atd_ok ? REV_UNPROVED : r->reason);
    if(r->at==REV_AT_DIAL) {
        if(now>=r->at0+ATD_MS) { r->late_hold=true; stop(r,o,r->reason); }
        if(now>=r->at0+LATE_MS) {
            // No new AT while the original ATD is outstanding, even in the late window.
            r->at=REV_AT_NONE;
            r->late_hold=false;
            o->desync();
            terminal(r,l,o,REV_END,no_proof_end(r));
        }
        return;
    }
    if(r->at && now>=r->at_by) {
        fail(r,l,o,r->at==REV_AT_END_CHECK ? REV_UNCONFIRMED : REV_UNPROVED);
        return;
    }
    if(r->at) return;
    if(r->retry_probe) {
        enum reverse_at at=r->retry_probe;
        if(now>=r->step_by) { fail(r,l,o,at==REV_AT_END_CHECK ? REV_UNCONFIRMED : REV_UNPROVED); return; }
        if(p==IDLE || p==TRANSITION || (r->retry_active && p!=ACTIVE)) return;
        if(at==REV_AT_END_CHECK && p==ACTIVE && !r->active) at=REV_AT_ACTIVE;
        if(at==REV_AT_END_CHECK && r->sco_by) return;
        r->retry_probe=REV_AT_NONE;
        r->retry_active=false;
        if(!clcc(r,l,o,at,r->step_by)) fail(r,l,o,at==REV_AT_END_CHECK ? REV_UNCONFIRMED : REV_UNPROVED);
        return;
    }
    if(!r->owned && now>=r->at0+LATE_MS) {
        terminal(r,l,o,REV_END,no_proof_end(r));
        return;
    }
    if(p==IDLE || p==TRANSITION) return;
    if(!r->owned && r->atd_done && r->seen_out) { probe(r,l,o,REV_AT_PROOF,now); return; }
    if(r->owned && !r->active && p==ACTIVE) { probe(r,l,o,REV_AT_ACTIVE,now); return; }
    if(can_clear(r,l,p,now)) probe(r,l,o,REV_AT_END_CHECK,now);
}

void reverse_result(reverse_t *r,const reverse_line_t *l,const reverse_ops_t *o,unsigned result,uint64_t now)
{
    if(!r->at) {
        if(r->started && !r->terminal && progress(l)!=IDLE && result>=2 && result<=4)
            r->reason=result==3 ? REV_BUSY : result==4 ? REV_NO_ANSWER : REV_UNAVAILABLE;
        return;
    }
    reverse_step(r,l,o,now);
    enum reverse_at at=r->at;
    if(!at) return;
    r->at=REV_AT_NONE;
    if(at==REV_AT_DRAIN) {
        if(r->started && !r->atd_done) {
            // A revoked ATD's terminal can release the line, never restore its rights.
            r->late_hold=(result==0 && now>=r->at0+ATD_MS) ||
                (result==1 && now>=r->at0+ATD_TIMEOUT_SIGNATURE_MS);
        }
        reverse_step(r,l,o,now);
        return;
    }
    enum progress p=progress(l);
    if(at==REV_AT_PREFLIGHT) {
        if(result || r->rows || !l->wire || !l->idle_ok || l->generation!=r->generation || l->veto!=r->veto)
            terminal(r,l,o,REV_REFUSED,4);
        else if(!o->dial(r->number)) terminal(r,l,o,REV_REFUSED,5);
        else {
            r->started=true; r->at0=now; r->at=REV_AT_DIAL; r->at_by=now+ATD_MS;
            status(r,l,o,REV_STARTED,0);
        }
        return;
    }
    if(at==REV_AT_DIAL) {
        r->atd_done=true;
        if(result) {
            r->reason=result==3 ? REV_BUSY : result==4 ? REV_NO_ANSWER : REV_UNAVAILABLE;
            // Only a generic ERROR near Android's own dial timeout can leave a dial in flight.
            if(result!=1 || now<r->at0+ATD_TIMEOUT_SIGNATURE_MS) {
                r->late_hold=false;
                terminal(r,l,o,REV_END,r->reason);
                return;
            }
            r->late_hold=true;
            stop(r,o,r->reason);
        } else r->atd_ok=true;
        reverse_step(r,l,o,now);
        return;
    }
    if(at==REV_AT_CHUP) {
        if(r->phone && l->wire) o->reply(r->sid,r->token,result==0);
        r->phone=false;
        if(result) { fail(r,l,o,REV_UNCONFIRMED); return; }
        r->wait_idle=true;
        if(r->ended) ended(r,l,o);
        return;
    }
    bool matched=!result && r->rows==1 && r->row_match;
    bool early_active=r->row_status==0 && (p==DIALING || p==TRANSITION);
    if(matched && (l->generation!=r->generation || early_active) && !r->retry && now<r->step_by) {
        r->retry=true;
        r->retry_active=early_active;
        r->retry_probe=at;
        reverse_step(r,l,o,now);
        return;
    }
    bool phase=p==ACTIVE ? r->row_status==0 : p==DIALING && (r->row_status==2 || r->row_status==3);
    if(!matched || l->generation!=r->generation || !phase ||
       (at==REV_AT_ACTIVE && p!=ACTIVE)) {
        fail(r,l,o,at==REV_AT_END_CHECK ? REV_UNCONFIRMED : REV_UNPROVED);
        return;
    }
    if(at==REV_AT_END_CHECK) {
        // A temporary SCO loss neither spends the CIND retry nor authorizes this snapshot.
        // When SCO returns, reverse_step asks for a fresh CLCC before CHUP.
        if(r->sco_by) return;
        if(!can_clear(r,l,p,now) || !o->chup()) { fail(r,l,o,REV_UNCONFIRMED); return; }
        r->at=REV_AT_CHUP; r->at_by=now+AT_MS;
        return;
    }
    r->owned=true; r->idx=r->row_idx;
    if(!r->stop && r->atd_ok && !r->token) {
        r->token=o->token();
        if(!r->token) stop(r,o,REV_UNPROVED);
        else if(p==DIALING) status(r,l,o,REV_OWNED,0);
    }
    if(p==ACTIVE) {
        r->active=true; r->first_sco_by=now+SCO_FIRST_MS;
        if(!r->stop) {
            r->answered=true; status(r,l,o,REV_ANSWERED,0);
            if(!l->sco && !l->sco_busy) o->audio();
        }
    }
    reverse_step(r,l,o,now);
}