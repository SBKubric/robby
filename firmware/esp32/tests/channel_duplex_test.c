#include "channel.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

struct endpoint {
    channel_t ch;
    struct { uint8_t bytes[REC_HEADER+WIRE_AUDIO_MAX]; size_t len; } pending[8];
    unsigned n, slot, produced, heard, frames;
};

static bool write_bytes(void *ctx,const uint8_t *b,size_t n)
{
    struct endpoint *e=ctx;
    assert(e->n<8 && n<=sizeof e->pending[0].bytes);
    memcpy(e->pending[e->n].bytes,b,n);
    e->pending[e->n++].len=n;
    return true;
}
static bool line(void *ctx,channel_line_t *m) { (void)ctx; (void)m; return false; }
static bool has(void *ctx) { (void)ctx; return false; }
static channel_media_t media(void *ctx)
{
    struct endpoint *e=ctx;
    return (channel_media_t){.sid=1,.generation=1,.frames=e->frames};
}
static unsigned take(void *ctx,channel_media_t m,unsigned frames,uint32_t *slot,uint8_t out[][WIRE_PCM])
{
    (void)m;
    struct endpoint *e=ctx;
    if (!frames) frames=e->produced-e->slot;
    if (frames>e->produced-e->slot) return 0;
    *slot=e->slot;
    e->slot+=frames;
    if (out) memset(out,0,frames*WIRE_PCM);
    return frames;
}
static void play(void *ctx,channel_media_t m,uint32_t slot,const uint8_t in[WIRE_PCM])
{
    (void)m; (void)slot;
    struct endpoint *e=ctx;
    assert(in[0]==0 && in[1]==0);
    ++e->heard;
}
static void closed(void *ctx,enum channel_close why) { (void)ctx; (void)why; assert(false); }
static const channel_ops_t ops={.write=write_bytes,.line=line,.has_line=has,.media=media,.take=take,.play=play,.closed=closed};

static void open_endpoint(struct endpoint *e,unsigned frames,int direction)
{
    memset(e,0,sizeof *e);
    e->frames=frames;
    channel_open(&e->ch,&ops,e,0);
    e->ch.state=CH_READY;
    e->ch.wire.ready=true;
    memset(e->ch.wire.keys[2],direction,16);
    memset(e->ch.wire.keys[3],direction^1,16);
}
static void pump(struct endpoint *e,uint64_t t)
{
    unsigned n=e->n;
    channel_step(&e->ch,t,true);
    if (e->n!=n) channel_written(&e->ch,true,e->pending[n].len,t);
}
static void transfer(struct endpoint *from,struct endpoint *to,uint64_t now)
{
    for (unsigned i=0;i<from->n;++i)
        channel_feed(&to->ch,from->pending[i].bytes,from->pending[i].len,now);
    from->n=0;
}

static void both_windows(unsigned frames)
{
    struct endpoint a,b;
    open_endpoint(&a,frames,0); open_endpoint(&b,frames,1);
    unsigned records=6/frames;
    for (unsigned i=0;i<records;++i) {
        a.produced+=frames; b.produced+=frames;
        pump(&a,20*frames*i); pump(&b,20*frames*i);
    }
    assert(a.ch.window_closed && b.ch.window_closed && a.n==records && b.n==records);
    transfer(&a,&b,150); transfer(&b,&a,150);
    assert(a.heard==6 && b.heard==6 && a.ch.window_closed && b.ch.window_closed);
    a.produced+=frames; b.produced+=frames;
    pump(&a,249); pump(&b,249);
    assert(!a.n && !b.n && a.ch.skip_win==frames && b.ch.skip_win==frames);
    pump(&a,250); pump(&b,250);
    assert(a.n==1 && b.n==1 && a.pending[0].bytes[1]==CH_ACK && b.pending[0].bytes[1]==CH_ACK);
    transfer(&a,&b,251); transfer(&b,&a,251);
    assert(!a.ch.window_closed && !b.ch.window_closed && !a.ch.depth && !b.ch.depth);
    a.produced+=frames; b.produced+=frames;
    pump(&a,252); pump(&b,252);
    assert(a.n==1 && b.n==1 && a.pending[0].bytes[1]==CH_AUDIO && b.pending[0].bytes[1]==CH_AUDIO);
    assert(rec_u32(a.pending[0].bytes+16)==records && rec_u32(b.pending[0].bytes+16)==records);
    assert(rec_u32(a.pending[0].bytes+20)==6+frames && rec_u32(b.pending[0].bytes+20)==6+frames);
    transfer(&a,&b,253); transfer(&b,&a,253);
    assert(a.heard==6+frames && b.heard==6+frames);
}

int main(void)
{
    both_windows(1); both_windows(2);
    puts("Two real channel.c endpoints: simultaneous closed windows, 100-ms ACKs, ordered resume, frames=1/2");
}
