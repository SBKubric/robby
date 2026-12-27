#include "channel.h"
#include "pcm.h"
#include <assert.h>
#include <inttypes.h>
#include <stdio.h>
#include <string.h>

static pcm_t pcm;
static channel_t channel;
static size_t pending;
static unsigned output;
static uint64_t worker_ms;
static enum channel_close reason;
static void nonce(void *ctx,uint8_t out[32]) { (void)ctx; memset(out,1,32); }
static bool send(void *ctx,const uint8_t *b,size_t n)
{
    (void)ctx;
    assert(!pending && b[1]==CH_AUDIO);
    pending=n;
    ++output;
    return true;
}
static bool online(void *ctx) { (void)ctx; return true; }
static void command(void *ctx,const wire_frame_t *f,uint64_t t) { (void)ctx; (void)f; (void)t; }
static bool line(void *ctx,channel_line_t *l) { (void)ctx; (void)l; return false; }
static bool has(void *ctx) { (void)ctx; return false; }
static channel_media_t media(void *ctx) { (void)ctx; return (channel_media_t){.sid=1,.generation=1,.frames=1}; }
static unsigned take(void *ctx,channel_media_t m,unsigned frames,uint32_t *s,uint8_t out[][WIRE_PCM])
{
    (void)ctx; (void)m;
    return pcm_take(&pcm,frames,s,out,worker_ms);
}
static void play(void *ctx,channel_media_t m,uint32_t s,const uint8_t in[WIRE_PCM])
{
    (void)ctx; (void)m; (void)s; (void)in;
}
static void closed(void *ctx,enum channel_close why) { (void)ctx; reason=why; }
static const channel_ops_t ops={nonce,send,online,command,line,has,media,take,play,closed};

static bool run(bool congestion,unsigned w)
{
    pcm_clear(&pcm);
    pending=0; output=0; reason=0;
    channel_open(&channel,&ops,NULL,0);
    channel.window=w;
    channel.state=CH_READY;
    channel.wire.ready=true;
    uint32_t random=2;
    unsigned next_sco=7500, done_at=0, congested_until=0, events=0, ack=0;
    const unsigned end=600000000;
    for (unsigned planned=900;planned<end+100000;planned+=1000) {
        random=random*1664525u+1013904223u;
        unsigned now=planned+50+random%151;
        while (next_sco<=now && next_sco<end) {
            uint8_t b[120]; memset(b,1,sizeof b);
            pcm_sco(&pcm,b,sizeof b,false,next_sco/1000);
            next_sco+=7500;
        }
        if (pending && now>=done_at) {
            channel_written(&channel,true,pending,now/1000);
            pending=0;
            if (congestion && output%101==1 && now<end) {
                ++events;
                congested_until=now+30000;
            }
        }
        if (output>ack && !pending) {
            uint8_t b[8], a[4];
            rec_put_u32(a,ack=output);
            size_t n=rec_put(b,sizeof b,CH_ACK,a,4);
            channel_feed(&channel,b,n,now/1000);
        }
        worker_ms=now/1000;
        channel_step(&channel,worker_ms,now>=congested_until);
        if (pending && now>=done_at) done_at=now+3000;
        assert(!reason);
    }
    unsigned lost=(unsigned)pcm.produced-output;
    printf("PCM uplink W=%u: %u/%" PRIu64 " sent, %u lost with %u congestion events\n",w,output,pcm.produced,lost,events);
    assert(lost==channel.skip_busy && !channel.skip_win);
    return lost<=events;
}

int main(void)
{
    bool ok=true;
    const unsigned windows[]={SETUP_WINDOW_DEFAULT,9,SETUP_WINDOW_MAX};
    for (unsigned i=0;i<sizeof windows/sizeof *windows;++i) {
        ok &= run(false,windows[i]);
        ok &= run(true,windows[i]);
    }
    fflush(stdout);
    assert(ok);
}
