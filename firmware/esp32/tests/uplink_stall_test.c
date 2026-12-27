#include "channel.h"
#include "pcm.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

#define AT 3000000u
#define STALL 100000u

typedef struct {
    pcm_t pcm;
    unsigned now, sent, slot, before_n, after_n;
    uint64_t before_us, after_us;
    size_t pending;
} fixture_t;

static bool send(void *ctx,const uint8_t *b,size_t n)
{
    fixture_t *f=ctx;
    assert(!f->pending && b[1]==CH_AUDIO);
    uint32_t seq=rec_u32(b+REC_HEADER+12), slot=rec_u32(b+REC_HEADER+16);
    assert(seq==f->sent && (!seq || slot>f->slot));
    ++f->sent;
    f->slot=slot;
    f->pending=n;
    unsigned age=f->now-(slot+1)*20000;
    if (f->now<AT) { f->before_us+=age; ++f->before_n; }
    if (f->now>=AT+STALL+1000000+100000) { f->after_us+=age; ++f->after_n; }
    return true;
}
static bool line(void *ctx,channel_line_t *l) { (void)ctx; (void)l; return false; }
static bool has(void *ctx) { (void)ctx; return false; }
static channel_media_t media(void *ctx) { (void)ctx; return (channel_media_t){.sid=1,.generation=1,.frames=1}; }
static unsigned take(void *ctx,channel_media_t m,unsigned frames,uint32_t *s,uint8_t out[][WIRE_PCM])
{
    (void)m;
    fixture_t *f=ctx;
    return pcm_take(&f->pcm,frames,s,out,f->now/1000);
}
static void closed(void *ctx,enum channel_close why) { (void)ctx; (void)why; assert(false); }
static const channel_ops_t ops={.write=send,.line=line,.has_line=has,.media=media,.take=take,.closed=closed};

static bool run(bool freeze)
{
    fixture_t f={0};
    channel_t ch;
    channel_open(&ch,&ops,&f,0);
    ch.state=CH_READY;
    ch.wire.ready=true;
    unsigned sco=7500, completed=0, ack=0;
    for (f.now=400;f.now<6000000;f.now+=1000) {
        if (freeze && f.now>=AT && f.now<AT+STALL) f.now=AT+STALL+400;
        while (sco<=f.now) {
            uint8_t b[120]; memset(b,1,sizeof b);
            pcm_sco(&f.pcm,b,sizeof b,false,sco/1000);
            sco+=7500;
        }
        uint64_t ms=f.now/1000;
        if (f.pending && f.now>=completed) {
            channel_written(&ch,true,f.pending,ms);
            f.pending=0;
        }
        if (f.sent>ack && !f.pending) {
            uint8_t b[8], a[4];
            rec_put_u32(a,ack=f.sent);
            size_t n=rec_put(b,sizeof b,CH_ACK,a,4);
            channel_feed(&ch,b,n,ms);
        }
        channel_step(&ch,ms,freeze || f.now<AT || f.now>=AT+STALL);
        if (f.pending && f.now>=completed) completed=f.now+2000;
    }
    assert(f.before_n && f.after_n && !ch.skip_win);
    double before=(double)f.before_us/f.before_n/1000, after=(double)f.after_us/f.after_n/1000;
    printf("PCM uplink %s 100ms: age before %.3fms, after %.3fms, skipped %u\n",
           freeze?"stall":"cong",before,after,ch.skip_busy);
    return before-2.0<=after && after<=before+2.0;
}

int main(void)
{
    bool ok=run(true);
    ok &= run(false);
    fflush(stdout);
    assert(ok);
}
