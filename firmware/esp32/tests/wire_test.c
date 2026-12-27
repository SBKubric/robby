#include <assert.h>
#include <stdio.h>
#include <string.h>
#include "wire.h"
#include "rec.h"

static size_t unhex(uint8_t *out, const char *hex)
{
    size_t n = strlen(hex)/2;
    for (size_t i=0;i<n;++i) { unsigned x; assert(sscanf(hex+2*i,"%2x",&x)==1); out[i]=x; }
    return n;
}

int main(void)
{
    const char hello[] = "{\"v\":1,\"type\":\"hello\",\"nonce\":\"ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8=\"}\n";
    const char challenge[] = "{\"v\":1,\"type\":\"challenge\",\"nonce\":\"QEFCQ0RFRkdISUpLTE1OT1BRUlNUVVZXWFlaW1xdXl8=\",\"proof\":\"T6H6DUBsDGzUD4VY/GCBaddswjv0ziHeybI8MzKH1co=\"}\n";
    const char finish[] = "{\"v\":1,\"type\":\"finish\",\"proof\":\"7YeMei6pNE8AKwVrmLk2pd1/3/kIghQpc3SxRTOJMS8=\"}\n";
    uint8_t c[32], key[32];
    for (unsigned i = 0; i < 32; ++i) { c[i] = 32 + i; key[i] = i; }
    char line[WIRE_LINE + 1];
    assert(wire_hello(c, line, sizeof line) == strlen(hello));
    assert(strcmp(line, hello) == 0);
    wire_t w = {0};
    char bad[sizeof challenge];
    memcpy(bad, challenge, sizeof bad);
    bad[sizeof bad - 6] ^= 1;
    assert(!wire_finish(&w, key, c, bad, line, sizeof line));
    assert(!w.ready);
    assert(wire_finish(&w, key, c, challenge, line, sizeof line) == strlen(finish));
    assert(strcmp(line, finish) == 0);

    const char body[] = "{\"state\":\"ringing\"}";
    const uint64_t sid = UINT64_C(0x0102030405060708);
    assert(wire_write(&w, W_CALL, sid, (const uint8_t *)body, strlen(body), line, sizeof line));
    assert(strcmp(line, "{\"v\":1,\"type\":\"call\",\"sid\":\"0102030405060708\",\"seq\":\"00000000\",\"data\":\"ajz1PyN0TqShKqmpWt54wGIPiegCFdQDfV54ftPITCdXGAw=\"}\n") == 0);
    const char start[] = "{\"v\":1,\"type\":\"audio_start\",\"sid\":\"0102030405060708\",\"seq\":\"00000000\",\"data\":\"YPOErNQEmM8RjxNwFUUPwWxQ\"}\n";
    wire_frame_t f;
    assert(wire_read(&w, start, &f));
    assert(f.type == W_AUDIO_START && f.sid == sid && f.len == 2 && f.body[0] == 0x9c && f.body[1] == 0x40);

    // Control bytes above remain the published v1 vectors, even though
    // the old audio_start body will now be rejected by application policy.
    wire_t fresh=w;
    const char in_hex[] = "a58000c8524202800102030405060708000000010000000300000002d7f9d77d79405c47473f132c98035234d33c4b2a7fb0d50ba297998b02001991ce360ea931dea5de433f50f282cfb358b54fb722ab1861d220addcd6d7d8177c46afa3dd7094ef85533889e1839aed7ef0ee3143fe12247ee77e24b1596f8a01cb2e621f15c97e294597aade372b3e4e60a786b697ea5bcdc34a2df1cfe0133d00e34523e169d04b94eb1ecab2f2507c7643858ef8dd1f6c0225c80a7b67e5e22e9cb99a5b50c26770f21ab5d8553823";
    const char out_hex[] = "a58000c8524202800102030405060708000000000000000000000000c2c1cd7f0f77d82e2e37a8873a16ad70bc3d0292166fe38245c97273f55185ff9177887c9d7ac6914ff9bf598315d537d7a4d79ce6052380431a2ac2a1b2c97a00a7cd95d9bf3c233dad730a1215338164313824182a53dd2c47a9c3f632351154c3e755f42aa616dd7fe45f5c647a817781e664f353e55491540795d54daf2ec5db73ca5e4987a600f8cde64cc745619c52c2468b0800ec213b3bfef5327b26f362c1cfa5d3c6343e25781e0a9037fd";
    uint8_t in[204], expect[204], out[204], bodybuf[WIRE_AUDIO_MAX];
    assert(unhex(in,in_hex)==sizeof in && unhex(expect,out_hex)==sizeof expect);
    wire_audio_t audio;
    assert(!wire_audio_read(&w,in+4,200,&audio) && !w.ready); // Seq gap.
    wire_t phone=fresh;
    memcpy(phone.keys[2],fresh.keys[3],16);
    memcpy(phone.keys[3],fresh.keys[2],16);
    w=phone; w.audio_rx=1;
    assert(wire_audio_read(&w,in+4,200,&audio));
    assert(w.audio_rx==2 && audio.sid==sid && audio.slot==3 && audio.ack==2 && audio.frames==1);
    for (unsigned i=0;i<WIRE_ULAW;++i) assert(audio.ulaw[i]==i);
    assert(!wire_audio_read(&w,in+4,200,&audio) && !w.ready); // Replay.
    w=phone; w.audio_rx=1;
    in[203]^=1;
    assert(!wire_audio_read(&w,in+4,200,&audio) && !w.ready);
    in[203]^=1;
    w=phone;
    audio=(wire_audio_t){.sid=sid,.frames=1};
    memset(audio.ulaw,0xff,WIRE_ULAW);
    assert(wire_audio_write(&w,&audio,bodybuf)==200);
    assert(rec_put(out,sizeof out,0x80,bodybuf,200)==sizeof out && !memcmp(out,expect,sizeof out));
    w=fresh;
    assert(wire_audio_read(&w,out+4,200,&audio) && audio.sid==sid && audio.ack==0 && audio.slot==0);
    for (unsigned i=0;i<WIRE_ULAW;++i) assert(audio.ulaw[i]==0xff);
    w.audio_tx=1;
    audio.slot=3; audio.ack=2;
    for (unsigned i=0;i<WIRE_ULAW;++i) audio.ulaw[i]=i;
    assert(wire_audio_write(&w,&audio,bodybuf)==200);
    assert(rec_put(out,sizeof out,0x80,bodybuf,200)==sizeof out && !memcmp(out,in,sizeof out));
    w=fresh;
    assert(!wire_read(&w,start,&f) && !w.ready);
    puts("Wire: v1 control and both AUDIO v2 vectors, strict seq and bad tag");
}
