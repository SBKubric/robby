#include "reverse_call.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

#define SID (WIRE_OUT_SID|1)
static reverse_t r;
static reverse_line_t l;
static unsigned count[256], code, dials, queries, chups, audio, mutes, desync, replies;
static bool ack;
static uint32_t serial;
static const char number[]="+73000000000"; // Synthetic fixture, never dialled.
static bool query(void) { ++queries; return true; }
static bool dial(const char *n) { assert(!strcmp(n,number)); ++dials; return true; }
static bool chup(void) { ++chups; return true; }
static void connect_audio(void) { ++audio; }
static void mute(void) { ++mutes; }
static uint32_t token(void) { return ++serial; }
static void status(uint64_t sid,unsigned p,unsigned c,uint32_t t)
{ assert(wire_outgoing_sid(sid)); ++count[p]; code=c; if(p==2 || p==4) assert(sid==SID && t==r.token && t); }
static void reply(uint64_t sid,uint32_t t,bool ok) { assert(sid==SID && t==r.token); ++replies; ack=ok; }
static void repair(void) { ++desync; }
static const reverse_ops_t ops={query,dial,chup,connect_audio,mute,token,status,reply,repair};
static void reset(void)
{
    r=(reverse_t){0}; l=(reverse_line_t){.wire=true,.slc=true,.idle_ok=true};
    memset(count,0,sizeof count); code=dials=queries=chups=audio=mutes=desync=replies=0;
}
static void begin(void) { assert(reverse_dial(&r,&l,&ops,SID,(const uint8_t *)number,strlen(number),1000)); }
static void result(unsigned at,uint64_t t) { reverse_result(&r,&l,&ops,at,t); }
static void step(uint64_t t) { reverse_step(&r,&l,&ops,t); }
static void cind(int call,int setup,int held,uint64_t t)
{
    bool same_dialing=l.setup==2 && setup==3;
    if(l.call!=call || l.held!=held || (l.setup!=setup && !same_dialing)) ++l.generation;
    l.call=call; l.setup=setup; l.held=held; step(t);
}
static void row(int idx,int status,const char *n) { reverse_row(&r,idx,true,true,status,n); }
static void launch(void) { begin(); result(0,1001); assert(dials==1 && count[1]==1 && !chups); }
static void owned(bool ok_first)
{
    launch(); if(ok_first) result(0,1002);
    cind(0,2,0,1003); if(!ok_first) result(0,1004);
    row(3,3,"8 (300) 000-00-00"); result(0,1005); assert(count[2]==1 && !chups);
}
static void active(bool sco)
{
    owned(true); if(sco) { l.sco=true; step(1006); }
    cind(1,0,0,1010); row(3,0,number); result(0,1011); assert(count[4]==1 && !chups);
}
static void cancel(uint64_t t) { assert(reverse_cancel(&r,&l,&ops,SID,t)); }

static void proof_failures(void)
{
    for (unsigned i=0;i<10;++i) {
        reset(); launch(); result(0,1002); cind(0,3,0,1003);
        if(i==1 || i==2) for(unsigned j=0;j<i+1;++j) row(3,2,number);
        if(i==3) row(3,2,NULL);
        if(i==4) row(3,2,"+73000000001");
        if(i==5) reverse_row(&r,3,false,true,2,number);
        if(i==6) reverse_row(&r,3,true,false,2,number);
        if(i==7) row(0,2,number);
        if(i==8) { row(3,2,number); cind(0,3,1,1004); }
        if(i==9) { row(3,2,number); ++l.veto; step(1004); }
        result(0,1005); assert(count[5]==1 && code==6 && !chups && !count[2]);
    }
    reset(); owned(true); cind(1,0,0,1010); row(4,0,number); result(0,1011);
    assert(count[5]==1 && code==6 && !chups);
}

static void endings(void)
{
    reset(); begin(); cancel(1001); result(0,1002); assert(!dials && count[5]==1 && code==1);
    reset(); begin(); ++l.veto; step(1001); result(0,1002); assert(!dials && count[127]==1 && code==4);
    reset(); launch(); ++l.veto; step(1002); result(0,1003); assert(!chups && code==6);
    reset(); launch(); cancel(1002); cind(0,2,0,1003); result(0,1004);
    row(3,2,number); result(0,1005); row(3,3,number); result(0,1006); assert(chups==1 && !count[2]);
    result(0,1007); cind(0,0,0,1008); step(1158); assert(count[5]==1 && code==1);
    reset(); owned(true); cancel(1006); row(3,2,number); result(0,1007); assert(chups==1);
    cind(0,0,0,1008); result(0,1009); assert(!count[5]);
    cind(1,0,0,1157); assert(!count[5] && chups==1); // Not idle, just promoted while CHUP was in flight.
    step(2807); assert(count[5]==1 && code==8 && chups==1);
    reset(); active(true); assert(!reverse_hangup(&r,&l,&ops,SID,r.token+1,1012));
    assert(reverse_hangup(&r,&l,&ops,SID,r.token,1012)); row(3,0,number); result(0,1013);
    cind(0,0,0,1014); assert(!count[5]); result(0,1015);
    assert(chups==1 && replies==1 && ack && count[5]==1 && code==1);
    reset(); owned(true); l.wire=false; step(1006); row(3,3,number); result(0,1007); assert(chups==1);
    reset(); owned(true); l.slc=false; step(1006); assert(!chups && !r.sid && !r.number[0]);
    reset(); owned(true); cancel(1006); row(3,2,number); ++l.veto; result(0,1007); assert(!chups);
    reset(); owned(true); step(61000); assert(!chups); step(61001); row(3,2,number); result(0,61002);
    assert(chups==1); result(0,61003); cind(0,0,0,61004); step(61154); assert(code==5);
}

static void sco_cases(void)
{
    reset(); active(false); assert(audio==1); cancel(1012); assert(!chups && queries==3);
    step(5010); assert(queries==3); step(5011); row(3,0,number); result(0,5012);
    assert(chups==1); result(0,5013); cind(0,0,0,5014); assert(count[5]==1 && code==9);
    reset(); active(true); l.sco=false; step(1100); cancel(1101); cind(0,0,0,2099);
    assert(!chups && code==1);
    reset(); active(true); l.sco=false; step(1100); cind(0,0,0,2099); assert(!chups && code==0);
    reset(); active(true); l.sco=false; step(1100); cancel(1101); l.sco=true; step(2099);
    row(3,0,number); result(0,2100); assert(chups==1);
    reset(); active(true); l.sco=false; step(1100); cancel(1101); l.sco=true; step(2100);
    assert(!chups && code==7 && count[5]==1);
    reset(); owned(true); l.sco=true; step(1100); cancel(1101); row(3,2,number); result(0,1102); assert(chups==1);
    reset(); launch(); l.sco=true; step(1002); assert(!count[4] && !chups && !audio);
    cind(0,2,0,1003); cind(1,0,0,1004); result(0,1005);
    row(3,0,number); result(0,1006); assert(count[4]==1 && !count[2] && !audio);
    reset(); owned(true); l.sco=true; step(1006); l.sco=false; step(1100);
    cancel(1101); cind(0,0,0,2099); step(2249); assert(code==1 && !chups);
    reset(); active(false); l.sco=true; step(5011); assert(r.stop);
    row(3,0,number); result(0,5012); assert(chups==1);
}

static void timing(void)
{
    for(unsigned dt=149;dt<=150;++dt) {
        reset(); owned(true); cind(0,0,0,1010); cind(1,0,0,1010+dt);
        if(dt==149) { row(3,0,number); result(0,1160); assert(count[4]==1); }
        else assert(!chups && !count[4] && count[5]==1);
    }
    for(unsigned ok=0;ok<2;++ok) {
        reset(); launch(); if(!ok) result(1,11001); else step(12001);
        cind(0,2,0,12500); if(ok) result(0,12999);
        row(3,3,number); result(0,14500); row(3,2,number); result(0,14501);
        assert(chups==1 && !count[2] && !count[4]);
    }
    reset(); owned(true); cind(0,0,0,1010); cind(0,3,0,1100);
    cancel(1101); assert(count[5]==1 && code==6 && !chups);
    reset(); owned(true); cind(1,0,0,1010);
    // Normal CIND transition makes the old snapshot stale while the query is still draining.
    row(3,0,number); ++l.generation; result(0,1011); assert(queries==4 && !count[4]);
    row(3,0,number); result(0,1012); assert(count[4]==1 && !chups);
    reset(); launch(); step(13001); assert(!chups && !count[5]);
    cind(0,3,0,13500); step(15001);
    result(0,15002); // Too late: no new proof after the original ATD window closed.
    assert(desync==1 && count[5]==1 && !count[2] && !chups && queries==1);
    reset(); launch(); cancel(1002); result(1,11001); step(15001);
    assert(!chups && count[5]==1 && code==8); // No GSM disappearance was observed.
    reset(); launch(); result(1,11001); step(15001); assert(!chups && count[5]==1 && code==4);
    reset(); launch(); result(1,11001); cind(0,2,0,11002);
    row(3,3,number); result(0,11003); row(3,2,number); result(0,11004);
    result(0,11005); cind(0,0,0,11006); step(11156);
    assert(chups==1 && count[5]==1 && reverse_busy(&r) && !r.number[0]);
    step(15000); assert(reverse_busy(&r)); step(15001); assert(!reverse_busy(&r));
    for(unsigned at=2;at<=4;++at) {
        reset(); launch(); result(at,1100); cind(0,2,0,1200); cind(0,0,0,1300); step(1450);
        assert(count[5]==1 && code==(at==2?4:at==3?2:3) && !chups);
    }
    for(unsigned rows=1;rows<=3;++rows) {
        reset(); begin();
        for(unsigned j=0;j<rows;++j) row(3,3,number);
        result(0,1001); assert(count[127]==1 && code==4 && !dials && !chups);
    }
    reset(); begin(); step(2800); assert(!dials && count[127]==1); step(4600); assert(desync==1);
    reset(); begin(); assert(!reverse_dial(&r,&l,&ops,SID,(const uint8_t *)number,strlen(number),1001));
    assert(!dials);
}

static void clcc_before_cind(void)
{
    reset(); owned(true); l.sco=true; step(1006); cancel(1007);
    row(3,0,number); result(0,1008); // Same row, ACTIVE before either CIND.
    assert(!count[5] && queries==3 && !chups);
    step(1009); assert(queries==3 && !chups);
    cind(1,3,0,1010); cind(1,0,0,1011);
    row(3,0,number); result(0,1012);
    if(!chups) { row(3,0,number); result(0,1013); }
    assert(chups==1 && !count[4]);
    result(0,1014); cind(0,0,0,1015); assert(chups==1 && code==1);

    reset(); owned(true); cancel(1006); row(3,0,number); result(0,1010);
    cind(1,0,0,2806); assert(count[5]==1 && code==8 && !chups);
}
static void fast_error_manual_dial(void)
{
    reset(); launch(); result(1,2001); // Not the Android ten-second timeout.
    cind(0,2,0,9001);
    row(3,3,number); result(0,9002); row(3,2,number); result(0,9003);
    assert(count[5]==1 && code==4 && !reverse_busy(&r) && !chups && queries==1);
    for (unsigned dt=8999;dt<=9000;++dt) {
        reset(); launch(); result(1,1001+dt);
        cind(0,3,0,12001); row(3,3,number); result(0,12002);
        row(3,2,number); result(0,12003);
        assert(chups==(dt==9000) && !count[2] && !count[4]);
    }
}
static void late_atd_terminal(void)
{
    for(unsigned at=0;at<=1;++at) {
        reset(); launch(); step(13001); // Still the original ATD at 12 s.
        cind(0,2,0,13501); assert(!chups && queries==1);
        result(at,14501); row(3,3,number); result(0,14502);
        row(3,2,number); result(0,14503);
        assert(chups==1 && !count[2] && !count[4] && !desync);
    }
    reset(); launch(); cind(0,3,0,14001); result(0,15001);
    row(3,3,number); result(0,15002); assert(!chups && queries==1 && desync==1);
}
static void release_revoked_atd_after_terminal(void)
{
    for (unsigned at=0;at<=1;++at) {
        reset(); launch();
        ++l.veto; step(1002); // RING revoked the episode while ATD was outstanding.
        assert(reverse_busy(&r) && !chups);
        result(at,2001); assert(!reverse_busy(&r) && !chups);
    }
}
static void wrong_cleanup_clcc(void)
{
    for(unsigned i=0;i<5;++i) {
        reset(); active(true); cancel(1012); assert(queries==4);
        if(i==0) row(4,0,number);
        if(i==1) row(3,0,"+73000000001");
        if(i==2) reverse_row(&r,3,true,false,0,number);
        if(i==3) row(3,1,number);
        if(i==4) { row(3,0,number); row(4,0,number); }
        result(0,1013); assert(!chups && count[5]==1 && code==8);
        row(3,0,number); result(0,1014); assert(!chups && count[5]==1);
    }
}
static void chup_error_no_retry(void)
{
    reset(); active(true); assert(reverse_hangup(&r,&l,&ops,SID,r.token,1012));
    row(3,0,number); result(0,1013); assert(chups==1);
    result(1,1014); assert(count[5]==1 && code==8 && replies==1 && !ack);
    cancel(1015); step(70000); assert(chups==1 && count[5]==1);
}
int main(int argc,char **argv)
{
    if(argc==1 || !strcmp(argv[1],"clcc-before-cind")) clcc_before_cind();
    if(argc==1 || !strcmp(argv[1],"fast-error")) fast_error_manual_dial();
    if(argc==1 || !strcmp(argv[1],"late-atd")) late_atd_terminal();
    if(argc==1 || !strcmp(argv[1],"revoked-atd")) release_revoked_atd_after_terminal();
    if(argc==1 || !strcmp(argv[1],"wrong-cleanup")) wrong_cleanup_clcc();
    if(argc==1 || !strcmp(argv[1],"chup-error")) chup_error_no_retry();
    if(argc==1) { proof_failures(); endings(); sco_cases(); timing(); }
    puts("Reverse call: proof, cancellation, late ATD, SCO matrix, boundaries and exactly-once CHUP");
}
