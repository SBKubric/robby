#include "channel.h"
#include "trace.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

static const char challenge[]="{\"v\":1,\"type\":\"challenge\",\"nonce\":\"QEFCQ0RFRkdISUpLTE1OT1BRUlNUVVZXWFlaW1xdXl8=\",\"proof\":\"T6H6DUBsDGzUD4VY/GCBaddswjv0ziHeybI8MzKH1co=\"}\n";
static const char start[]="{\"v\":1,\"type\":\"audio_start\",\"sid\":\"0102030405060708\",\"seq\":\"00000000\",\"data\":\"YPOErNQEmM8RjxNwFUUPwWxQ\"}\n";
static const char ota_query[]="{\"v\":1,\"type\":\"fw_query\",\"sid\":\"0000000000000000\",\"seq\":\"00000000\",\"data\":\"gd9CpGEUJ3NVIx70y6zfuQ==\"}\n";
static const char ota_begin[]="{\"v\":1,\"type\":\"fw_begin\",\"sid\":\"0000000000000000\",\"seq\":\"00000001\",\"data\":\"O3seEfk/47HQX5T5C5RuGEUzyevR+hqLQERP9yH+8YHRBdUyIXD5u9BUr9w8UbEsu9fDRZGm4KgYUueq9Diuna+B\"}\n";
static struct {
    enum channel_close why;
    bool active_write, refuse, control;
    unsigned writes, played, ready, commands, nframes;
    uint32_t first, slot_played;
    size_t n;
    uint8_t bytes[512];
    channel_media_t media;
} fake;
static channel_t c;
#ifdef CONFIG_ROBBY_TRACE
static trace_values_t rtt;
static unsigned setup_window;
void trace_push(enum trace_tag tag, trace_values_t values)
{
    if (tag==TRACE_audio_rtt) rtt=values;
    if (tag==TRACE_channel_setup) setup_window=values.n[0];
}
#endif
static uint8_t setup[38];
static void nonce(void *ctx,uint8_t out[32]) { (void)ctx; for (unsigned i=0;i<32;++i) out[i]=32+i; }
static bool write_bytes(void *ctx,const uint8_t *b,size_t n)
{
    (void)ctx;
    assert(!fake.active_write && n<=sizeof fake.bytes);
    if (fake.refuse) return false;
    fake.active_write=true; fake.n=n; memcpy(fake.bytes,b,n); ++fake.writes;
    return true;
}
static bool online(void *ctx) { (void)ctx; ++fake.ready; return true; }
static void command(void *ctx,const wire_frame_t *cmd,uint64_t now)
{
    (void)ctx; (void)now;
    assert((cmd->type==W_AUDIO_START && cmd->len==2) ||
           (cmd->type==W_FW_QUERY && !cmd->sid && !cmd->len) ||
           (cmd->type==W_FW_BEGIN && !cmd->sid && cmd->len==50));
    ++fake.commands;
}
static bool line(void *ctx,channel_line_t *out)
{
    (void)ctx;
    if (!fake.control) return false;
    *out=(channel_line_t){.type=W_HFP,.len=1,.body={1}};
    fake.control=false;
    return true;
}
static bool has_line(void *ctx) { (void)ctx; return fake.control; }
static channel_media_t media(void *ctx) { (void)ctx; return fake.media; }
static unsigned take(void *ctx,channel_media_t m,unsigned frames,uint32_t *slot,uint8_t out[][WIRE_PCM])
{
    (void)ctx; assert(m.sid==fake.media.sid);
    if (!frames) frames=fake.nframes;
    if (!frames || frames>fake.nframes) return 0;
    *slot=fake.first+fake.nframes-frames;
    if (out) memset(out,0,frames*WIRE_PCM);
    fake.nframes=0;
    return frames;
}
static void play(void *ctx,channel_media_t m,uint32_t slot,const uint8_t in[WIRE_PCM])
{
    (void)ctx; assert(m.sid==fake.media.sid && in[0]==0 && in[1]==0);
    ++fake.played; fake.slot_played=slot;
}
static void closed(void *ctx,enum channel_close reason)
{
    (void)ctx; assert(!fake.why); fake.why=reason; fake.active_write=false;
}
static const channel_ops_t ops={nonce,write_bytes,online,command,line,has_line,media,take,play,closed};
static void open_channel(void)
{
    memset(&fake,0,sizeof fake);
    channel_open(&c,&ops,NULL,0);
    memcpy(setup,"RBY2\x02\x00",6);
    for (unsigned i=0;i<32;++i) setup[6+i]=i;
}
static void feed(unsigned type,const void *body,size_t n,uint64_t now)
{
    uint8_t b[512]; size_t len=rec_put(b,sizeof b,type,body,n); assert(len);
    channel_feed(&c,b,len,now);
}
static void complete(uint64_t now)
{
    assert(fake.active_write); fake.active_write=false; channel_written(&c,true,fake.n,now);
}
static void start_handshake(void)
{
    uint8_t b[42]; assert(rec_put(b,sizeof b,CH_SETUP,setup,sizeof setup)==sizeof b);
    for (unsigned i=0;i<sizeof b;++i) channel_feed(&c,b+i,1,1);
    assert(c.state==CH_HANDSHAKE);
#ifdef CONFIG_ROBBY_TRACE
    assert(setup_window==((setup[5]&0x7f) ? (setup[5]&0x7f) : 6));
#endif
    channel_step(&c,2,true);
    assert(fake.writes==1 && fake.bytes[1]==CH_LINE && strstr((char *)fake.bytes+4,"hello"));
    complete(3);
}
static void ready_flags(unsigned flags)
{
    open_channel(); setup[5]=flags; start_handshake();
    feed(CH_LINE,challenge,strlen(challenge),4);
    channel_step(&c,5,true);
    assert(fake.writes==2 && fake.ready==1 && c.state==CH_READY);
    complete(6);
    for (unsigned i=0;i<32;++i) assert(!c.key[i] && !c.nonce[i]);
}
static void ready(void) { ready_flags(0); }
static void expect_closed(enum channel_close why)
{
    const uint8_t *p=(const uint8_t *)&c;
    assert(fake.why==why && c.state==CH_CLOSED);
    for (size_t i=0;i<sizeof c;++i) assert(!p[i]);
}
static void ack(uint32_t n,uint64_t now)
{
    uint8_t b[4]; rec_put_u32(b,n); feed(CH_ACK,b,4,now);
}
static void incoming(uint64_t sid,unsigned frames,uint64_t now,bool corrupt)
{
    wire_t remote={.ready=true,.audio_tx=c.wire.audio_rx};
    memcpy(remote.keys[2],c.wire.keys[3],16);
    wire_audio_t f={.sid=sid,.slot=20,.frames=frames,.ack=c.peer_ack};
    memset(f.ulaw,0xff,sizeof f.ulaw);
    uint8_t b[WIRE_AUDIO_MAX]; size_t n=wire_audio_write(&remote,&f,b); assert(n);
    if (corrupt) b[n-1]^=1;
    feed(CH_AUDIO,b,n,now);
}
static void deadlines(void)
{
    open_channel(); channel_step(&c,7999,true); assert(c.state==CH_WAIT_SETUP);
    channel_step(&c,8000,true); expect_closed(CH_SETUP_TIMEOUT);
    open_channel(); start_handshake(); channel_step(&c,5000,true); assert(c.state==CH_HANDSHAKE);
    channel_step(&c,5001,true); expect_closed(CH_HANDSHAKE_TIMEOUT);
    open_channel(); feed(CH_SETUP,setup,sizeof setup,1); channel_step(&c,2,false);
    channel_step(&c,2002,false); expect_closed(CH_WRITE_TIMEOUT);
    open_channel(); feed(CH_SETUP,setup,sizeof setup,1); channel_step(&c,2,true);
    channel_step(&c,2002,true); expect_closed(CH_WRITE_TIMEOUT);
    open_channel(); feed(CH_SETUP,setup,sizeof setup,1); channel_step(&c,2,true);
    channel_written(&c,true,fake.n-1,3); expect_closed(CH_WRITE_ERROR);
    open_channel(); feed(CH_SETUP,setup,sizeof setup,1); channel_step(&c,2,true);
    channel_written(&c,false,fake.n,3); expect_closed(CH_WRITE_ERROR);
    open_channel(); fake.refuse=true; feed(CH_SETUP,setup,sizeof setup,1); channel_step(&c,2,true);
    expect_closed(CH_WRITE_ERROR);
    ready(); channel_step(&c,5004,true); assert(fake.writes==2);
    channel_step(&c,5005,true); assert(fake.writes==3 && fake.bytes[1]==CH_LINE); complete(5006);
    channel_step(&c,15004,true); expect_closed(CH_IDLE_TIMEOUT);
    ready(); fake.media=(channel_media_t){.sid=1,.generation=1,.frames=1};
    channel_step(&c,3004,true); expect_closed(CH_AUDIO_TIMEOUT);
    ready(); channel_close(&c,CH_PEER); expect_closed(CH_PEER);
    ready(); channel_close(&c,CH_LOCAL); expect_closed(CH_LOCAL); // carrier/HFP/rekey

    // Late but otherwise valid events may not roll a deadline forward.
    open_channel(); feed(CH_SETUP,setup,sizeof setup,8001); expect_closed(CH_SETUP_TIMEOUT);
    open_channel(); start_handshake();
    feed(CH_LINE,challenge,strlen(challenge),5002); expect_closed(CH_HANDSHAKE_TIMEOUT);
    open_channel(); feed(CH_SETUP,setup,sizeof setup,1); channel_step(&c,2,true);
    complete(2003); expect_closed(CH_WRITE_TIMEOUT);
    ready(); ack(0,15005); expect_closed(CH_IDLE_TIMEOUT);
    ready(); fake.media=(channel_media_t){.sid=1,.generation=1,.frames=1};
    channel_step(&c,10,true); ack(0,3005); expect_closed(CH_AUDIO_TIMEOUT);
}
static void setup_boundaries(void)
{
    const uint8_t invalid[]={5,13,16,255};
    for (unsigned i=0;i<sizeof invalid;++i) {
        open_channel(); setup[5]=invalid[i];
        feed(CH_SETUP,setup,sizeof setup,1);
        channel_step(&c,2,true);
        expect_closed(CH_PROTOCOL);
        assert(!fake.writes); // No HELLO, even if the worker has a write turn.
    }
    ready_flags(6);
    ready_flags(12);
}

static void records(void)
{
    open_channel(); feed(CH_LINE,challenge,strlen(challenge),1); expect_closed(CH_PROTOCOL);
    open_channel(); setup[3]='1'; feed(CH_SETUP,setup,sizeof setup,1); expect_closed(CH_PROTOCOL);
    open_channel(); channel_feed(&c,(const uint8_t *)"?",1,1); expect_closed(CH_PROTOCOL);
    open_channel(); start_handshake(); ack(0,4); expect_closed(CH_PROTOCOL);
    open_channel(); start_handshake(); feed(CH_SETUP,setup,sizeof setup,4); expect_closed(CH_PROTOCOL);
    open_channel(); start_handshake(); feed(CH_LINE,"abc\nxyz\n",8,4); expect_closed(CH_PROTOCOL);
    ready(); feed(CH_SETUP,setup,sizeof setup,10); expect_closed(CH_PROTOCOL);
    ready(); feed(CH_LINE,start,strlen(start),10); assert(fake.commands==1);
    feed(CH_LINE,start,strlen(start),11); expect_closed(CH_PROTOCOL);
    ready(); ack(1,10); expect_closed(CH_PROTOCOL);
    ready(); fake.media=(channel_media_t){1,1,1}; fake.nframes=1;
    channel_step(&c,10,true); complete(11); ack(1,12); ack(0,13); expect_closed(CH_PROTOCOL);
    ready(); fake.media=(channel_media_t){1,1,2};
    incoming(2,1,10,false); // Foreign SID consumes seq and is ACKed, not played.
    assert(c.wire.audio_rx==1 && !fake.played);
    incoming(1,2,11,false); assert(fake.played==2 && fake.slot_played==21);
    incoming(1,2,12,true); expect_closed(CH_PROTOCOL);
    ready(); fake.media=(channel_media_t){1,1,1};
    incoming(1,2,10,false); expect_closed(CH_PROTOCOL); // Authenticated, but wrong negotiated frame count.
    ready(); incoming(2,1,10,false);
    channel_step(&c,109,true); assert(fake.writes==2);
    channel_step(&c,110,true); assert(fake.bytes[1]==CH_ACK && rec_u32(fake.bytes+4)==1);
    complete(111);
    channel_step(&c,210,true); assert(fake.writes==3);
}
static void ota_records(void)
{
    uint8_t packet[512];
    size_t q = rec_put(packet,sizeof packet,CH_LINE,(const uint8_t *)ota_query,strlen(ota_query));
    size_t b = rec_put(packet+q,sizeof packet-q,CH_LINE,(const uint8_t *)ota_begin,strlen(ota_begin));
    assert(q && b);
    ready();
    channel_feed(&c,packet,q,10);
    assert(!fake.commands);
    expect_closed(CH_PROTOCOL);
    for (size_t split=0; split<=q+b; ++split) {
        ready_flags(0x89);
        assert(c.ota && c.window==9);
        channel_feed(&c,packet,split,10);
        channel_feed(&c,packet+split,q+b-split,11);
        assert(!fake.why && fake.commands==2 && c.wire.tcp_rx==2);
    }
    ready_flags(0x80);
    packet[4+(strstr(ota_query,"gd9Cp")-ota_query)] ^= 1;
    channel_feed(&c,packet,q,10);
    assert(!fake.commands);
    expect_closed(CH_PROTOCOL);
}

static void window(unsigned flags,unsigned frames)
{
    unsigned limit=flags ? flags : 6, records=limit/frames;
    ready_flags(flags); fake.media=(channel_media_t){1,1,frames}; fake.control=true;
    fake.nframes=frames; channel_step(&c,10,true);
    assert(fake.bytes[1]==CH_LINE && !c.wire.audio_tx && !c.skip_busy && fake.nframes==frames);
    channel_step(&c,20,true); assert(!c.skip_busy && !c.wire.audio_tx && fake.nframes==frames);
    complete(21);
    uint64_t now=30;
    for (unsigned i=0;i<records;++i) {
        fake.first=i*frames; fake.nframes=frames;
        channel_step(&c,now,true);
        assert(fake.bytes[1]==CH_AUDIO && c.wire.audio_tx==i+1 && rec_u32(fake.bytes+20)==fake.first);
        assert(fake.n==44+frames*160 && c.depth==(i+1)*frames);
        complete(now+1); now+=20*frames;
    }
    fake.first+=frames; fake.nframes=frames; channel_step(&c,now,true);
    assert(c.wire.audio_tx==records && c.skip_win==frames && c.peak_window==records*frames);
    ack(1,now+1);
    fake.first+=frames; fake.nframes=frames; channel_step(&c,now+20*frames,true);
    assert(rec_u32(fake.bytes+20)==fake.first && c.wire.audio_tx==records+1);
    complete(now+20*frames+1);
    ack(c.wire.audio_tx,now+20*frames+2001); expect_closed(CH_WINDOW_TIMEOUT);
}

#ifdef CONFIG_ROBBY_TRACE
static void cumulative_rtt(void)
{
    ready_flags(9);
    fake.media=(channel_media_t){1,1,2};
    for (unsigned i=0;i<3;++i) {
        uint64_t now=30+40*i;
        fake.first=2*i; fake.nframes=2;
        channel_step(&c,now,true);
        channel_dispatched(&c,now+2);
        complete(now+7);
    }
    ack(3,213); // One standalone ack for three records (not six frames).
    ack(3,214);
    channel_report_rtt(&c);
    assert(rtt.n[0]==101 && rtt.n[1]==142 && rtt.n[2]==181 && rtt.n[3]==3);
    channel_report_rtt(&c);
    assert(!rtt.n[0] && !rtt.n[1] && !rtt.n[2] && !rtt.n[3]);
}
#endif

static void exhausted_nonce(void)
{
    ready(); fake.media=(channel_media_t){1,1,1};
    c.wire.audio_tx=c.peer_ack=UINT32_MAX-1;
    fake.nframes=1;
    channel_step(&c,10,true);
    assert(fake.bytes[1]==CH_AUDIO && rec_u32(fake.bytes+REC_HEADER+12)==UINT32_MAX-1);
    complete(11); ack(UINT32_MAX,12);
    unsigned writes=fake.writes;
    ++fake.first; fake.nframes=1;
    channel_step(&c,30,true);
    expect_closed(CH_WRITE_ERROR);
    assert(fake.writes==writes); // No unrepresentable next ACK or reused nonce.

    ready(); c.wire.tcp_tx=UINT32_MAX;
    fake.control=true; channel_step(&c,10,true);
    assert(fake.bytes[1]==CH_LINE && strstr((char *)fake.bytes+REC_HEADER,"\"seq\":\"ffffffff\""));
    complete(11);
    writes=fake.writes;
    fake.control=true; channel_step(&c,12,true);
    expect_closed(CH_WRITE_ERROR);
    assert(fake.writes==writes);
}
int main(void)
{
    setup_boundaries();
    for (unsigned frames=1;frames<=2;++frames) {
        for (unsigned w=6;w<=12;++w) window(w,frames);
        window(0,frames); // Previous W=12 must not leak into legacy SETUP.
    }
    deadlines(); records(); ota_records(); exhausted_nonce();
#ifdef CONFIG_ROBBY_TRACE
    cumulative_rtt();
#endif
    puts("Channel: deadlines, W=6..12 / frames=1,2, ACK, frames mismatch and seq exhaustion");
}
