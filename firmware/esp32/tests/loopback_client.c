#define _POSIX_C_SOURCE 200809L
#include <assert.h>
#include <errno.h>
#include <inttypes.h>
#include <poll.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include "channel.h"
#include "pcm.h"

#define GAP_SLOT 320u
#define SLOTS 1024u
#define TOKEN 5u

// Only the pipe and the HFP/SCO boundary are fixtures. The bytes, clocks,
// writer completion, receive/playout, and all crypto pass through main/.
static struct fixture {
    channel_t ch;
    channel_media_t media;
    pcm_t pcm;
    channel_line_t events[4];
    unsigned event_head, event_count;
    enum channel_close reason;
    bool quiet, corrupt_out, drop_out, received[SLOTS], gap_silenced;
    uint64_t now, next_sco, ready_at, start_at, full_at;
    size_t written;
    unsigned starts, rx[2], played[2], tx[2], window_skips, peer_pings;
    unsigned acks, max_ack_ms, gap_neighbours;
} f;

static uint64_t millis(void)
{
    struct timespec t;
    assert(clock_gettime(CLOCK_MONOTONIC,&t)==0);
    return (uint64_t)t.tv_sec*1000 + t.tv_nsec/1000000;
}

static int sample(unsigned way, uint64_t sid, unsigned slot, unsigned i)
{
    return (int)((137u*slot+173u*i+997u*way+113u*(sid%97))%15001)-7500;
}

static void signal_frame(uint8_t out[WIRE_PCM], uint64_t sid, unsigned slot)
{
    for (unsigned i=0;i<WIRE_PCM/2;++i) {
        uint16_t u=(uint16_t)sample(0,sid,slot,i);
        out[2*i]=u; out[2*i+1]=u>>8;
    }
}

static void verify_frame(const uint8_t in[WIRE_PCM], uint64_t sid, unsigned slot, bool silent)
{
    for (unsigned i=0;i<WIRE_PCM/2;++i) {
        int v=in[2*i]+256*in[2*i+1];
        if (v>=32768) v-=65536;
        int error=v-sample(1,sid,slot,i);
        if (silent ? v!=0 : (error < -132 || error > 132)) {
            fprintf(stderr,"C playout: sid=%" PRIu64 " slot=%u sample=%u got=%d silent=%d\n",sid,slot,i,v,silent);
            assert(false);
        }
    }
}

static void nonce(void *ctx,uint8_t out[32])
{
    (void)ctx;
    for (unsigned i=0;i<32;++i) out[i]=32+i;
}

static bool write_bytes(void *ctx,const uint8_t *b,size_t n)
{
    (void)ctx;
    assert(!f.written && n>=REC_HEADER && b[0]==REC_MARKER);
    if (b[1]==CH_ACK) {
        unsigned elapsed=(unsigned)(f.now-f.ch.ack_since);
        assert(elapsed>=100 && elapsed<=130);
        if (elapsed>f.max_ack_ms) f.max_ack_ms=elapsed;
        ++f.acks;
    } else if (b[1]==CH_AUDIO) {
        assert(f.starts==1 || f.starts==2);
        bool first=f.tx[0]==0;
        f.tx[f.starts-1]+=(rec_u16(b+2)-WIRE_AUDIO_OVERHEAD)/WIRE_ULAW;
        if (first && f.drop_out) { f.written=n; return true; }
        if (first && f.corrupt_out) {
            uint8_t bad[REC_HEADER+WIRE_AUDIO_MAX];
            assert(n<=sizeof bad);
            memcpy(bad,b,n);
            bad[n-1]^=1;
            if (fwrite(bad,1,n,stdout)!=n || fflush(stdout)) return false;
            f.written=n;
            return true;
        }
    }
    // Split output too: the reader must preserve record boundaries on a stream.
    if (fwrite(b,1,2,stdout)!=2 || fflush(stdout) || fwrite(b+2,1,n-2,stdout)!=n-2 || fflush(stdout)) return false;
    f.written=n;
    return true;
}

static void queue(channel_line_t out)
{
    assert(f.event_count<sizeof f.events/sizeof f.events[0]);
    f.events[(f.event_head+f.event_count++)%(sizeof f.events/sizeof f.events[0])]=out;
}

static bool online(void *ctx)
{
    (void)ctx;
    f.ready_at=f.now;
    queue((channel_line_t){.type=W_HFP,.len=1,.body={1}});
    queue((channel_line_t){.type=W_CALL,.len=6,.body={0,0,0,0,0,0}});
    return true;
}

static void reply(const wire_frame_t *in,bool ok)
{
    queue((channel_line_t){.type=ok?W_ACK:W_ERROR,.sid=in->sid,.len=5,.body={in->type,0,0,0,TOKEN}});
}

static void command(void *ctx,const wire_frame_t *in,uint64_t now)
{
    (void)ctx;
    if (in->type==W_PING) { ++f.peer_pings; return; }
    // Synthetic HFP: the fixture supplies ACTIVE/SCO and owns the test sids.
    // It does not pretend to exercise CHECK/ANSWER, SPP security or call policy.
    switch (in->type) {
    case W_AUDIO_START:
        if (in->len!=2 || in->body[0]!=1 || (in->body[1]!=1 && in->body[1]!=2) || f.media.sid) {
            reply(in,false);
            break;
        }
        assert(f.starts<2);
        ++f.starts;
        f.start_at=now;
        f.next_sco=now+20;
        f.media=(channel_media_t){.sid=in->sid,.generation=f.media.generation+1,.frames=in->body[1]};
        pcm_clear(&f.pcm);
        f.pcm.paired=f.media.frames==2;
        memset(f.received,0,sizeof f.received);
        reply(in,true);
        break;
    case W_AUDIO_STOP:
        assert(in->sid==f.media.sid && !in->len);
        if (f.starts==1) f.window_skips=f.ch.skip_win;
        f.media=(channel_media_t){.generation=f.media.generation+1};
        pcm_clear(&f.pcm);
        reply(in,true);
        break;
    default: assert(false);
    }
}

static bool line(void *ctx,channel_line_t *out)
{
    (void)ctx;
    if (!f.event_count) return false;
    *out=f.events[f.event_head++%(sizeof f.events/sizeof f.events[0])];
    --f.event_count;
    return true;
}

static bool has_line(void *ctx) { (void)ctx; return f.event_count!=0; }
static channel_media_t media(void *ctx) { (void)ctx; return f.media; }
static unsigned take(void *ctx,channel_media_t m,unsigned frames,uint32_t *slot,uint8_t out[][WIRE_PCM])
{
    (void)ctx;
    assert(m.sid==f.media.sid);
    return pcm_take(&f.pcm,frames,slot,out,f.now);
}

static void play(void *ctx,channel_media_t m,uint32_t slot,const uint8_t in[WIRE_PCM])
{
    (void)ctx;
    assert(f.media.sid && m.sid==f.media.sid && slot<SLOTS && !f.received[slot]);
    assert(f.starts!=1 || slot!=GAP_SLOT);
    verify_frame(in,m.sid,slot,false);
    f.received[slot]=true;
    ++f.rx[f.starts-1];
    pcm_put(&f.pcm,slot,in);
}

static void closed(void *ctx,enum channel_close reason) { (void)ctx; f.reason=reason; }

static const channel_ops_t ops={nonce,write_bytes,online,command,line,has_line,media,take,play,closed};

static void sco_tick(void)
{
    if (f.quiet || !f.media.sid || f.now<f.next_sco) return;
    f.next_sco=f.now+20;
    unsigned slot=(unsigned)f.pcm.next;
    assert(slot<SLOTS);
    // A SCO packet can straddle two logical slots after clock slew. Verify
    // both actual fragments against the separately verified playout frames.
    uint8_t previous[WIRE_PCM+40];
    memcpy(previous,f.pcm.out,WIRE_PCM);
    memset(previous+WIRE_PCM,0,sizeof previous-WIRE_PCM);
    if (f.pcm.pad_bytes==2) memcpy(previous+WIRE_PCM,previous+WIRE_PCM-2,2);
    size_t at=f.pcm.take_at;
    size_t tail=at ? WIRE_PCM+f.pcm.pad_bytes-at : 0;
    if (tail>WIRE_PCM) tail=WIRE_PCM;
    uint8_t buffer[WIRE_PCM];
    signal_frame(buffer,f.media.sid,(unsigned)f.pcm.produced);
    pcm_sco(&f.pcm,buffer,sizeof buffer,false,f.now);
    if (tail) assert(!memcmp(buffer,previous+at,tail));
    if (tail==WIRE_PCM) return;
    bool warmup=f.pcm.next==slot;
    bool silent=warmup || !f.received[slot];
    verify_frame(f.pcm.out,f.media.sid,slot,silent);
    assert(!memcmp(buffer+tail,f.pcm.out,WIRE_PCM-tail));
    if (!silent) ++f.played[f.starts-1];
    if (f.starts==1 && !warmup) {
        if (slot==GAP_SLOT && silent) f.gap_silenced=true;
        if ((slot==GAP_SLOT-1 || slot==GAP_SLOT+1) && !silent) ++f.gap_neighbours;
    }
}

int main(int argc,char **argv)
{
    assert(argc==2);
    const char *test=argv[1];
    bool w9=!strcmp(test,"duplex-w9");
    bool positive=w9 || !strcmp(test,"duplex");
    bool window_timeout=!strcmp(test,"window-timeout");
    f.quiet=!strcmp(test,"audio-timeout");
    f.corrupt_out=!strcmp(test,"reverse-tag");
    f.drop_out=!strcmp(test,"reverse-seq");
    bool eof=positive || f.corrupt_out || f.drop_out;
    enum channel_close expected=eof?CH_PEER:window_timeout?CH_WINDOW_TIMEOUT:f.quiet?CH_AUDIO_TIMEOUT:CH_PROTOCOL;
    alarm(30);
    uint64_t t0=millis();
    channel_open(&f.ch,&ops,NULL,0);
    while (f.ch.state!=CH_CLOSED) {
        struct pollfd in={.fd=STDIN_FILENO,.events=POLLIN};
        int ok=poll(&in,1,2);
        if (ok<0 && errno==EINTR) continue;
        assert(ok>=0);
        f.now=millis()-t0;
        if (ok) {
            uint8_t bytes[137];
            ssize_t n=read(STDIN_FILENO,bytes,sizeof bytes);
            assert(n>=0);
            if (!n) channel_close(&f.ch,CH_PEER);
            else channel_feed(&f.ch,bytes,(size_t)n,f.now);
            if (f.ch.state==CH_CLOSED) break;
        }
        sco_tick();
        channel_step(&f.ch,f.now,true);
        if (positive && f.ch.state==CH_READY) assert(f.ch.window==(w9 ? 9 : 6));
        if (f.ch.window_closed && !f.full_at) f.full_at=f.ch.window_since;
        if (f.written) {
            channel_written(&f.ch,true,f.written,f.now);
            f.written=0;
        }
    }
    fprintf(stderr,"C %s: close=%d at=%" PRIu64 "ms\n",test,f.reason,f.now);
    assert(f.reason==expected || (!strcmp(test,"stop-body") && f.reason==CH_PEER));
    if (window_timeout) {
        assert(f.tx[0]==6 && f.now-f.full_at>=2000 && f.now-f.full_at<2100);
        fprintf(stderr,"C window full for %" PRIu64 "ms (first 6 frames)\n",f.now-f.full_at);
    }
    if (f.quiet) {
        assert(!f.tx[0] && f.now-f.start_at>=3000 && f.now-f.start_at<3100);
        fprintf(stderr,"C active silence for %" PRIu64 "ms without full window\n",f.now-f.start_at);
    }
    if (positive) {
        fprintf(stderr,"C verified TX/RX/played: %u/%u/%u + %u/%u/%u; gap=%d neighbours=%u window skips=%u; %u standalone ACK, max=%ums\n",
            f.tx[0],f.rx[0],f.played[0],f.tx[1],f.rx[1],f.played[1],f.gap_silenced,f.gap_neighbours,f.window_skips,f.acks,f.max_ack_ms);
        assert(f.ready_at<5000 && f.peer_pings && f.starts==2 && !f.media.sid);
        assert(f.tx[0]>=300 && f.rx[0]>=300 && f.played[0]>=300 && f.tx[1]>=16 && f.rx[1]>=16 && f.played[1]>=12);
        assert(f.gap_silenced && f.gap_neighbours==2 && f.window_skips && f.acks>=2);
    }
    return 0;
}
