#include <assert.h>
#include <stdio.h>
#include <string.h>
#include "wire.h"
#include "rec.h"
#include "mbedtls/base64.h"
#include "mbedtls/gcm.h"

static size_t unhex(uint8_t *out, const char *hex)
{
    size_t n = strlen(hex)/2;
    for (size_t i=0;i<n;++i) { unsigned x; assert(sscanf(hex+2*i,"%2x",&x)==1); out[i]=x; }
    return n;
}

#define OTA_LINE(name, seq, data) "{\"v\":1,\"type\":\"" name "\",\"sid\":\"0000000000000000\",\"seq\":\"" seq "\",\"data\":\"" data "\"}\n"
#define SHA_ABC "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
#define VER "302e322e302d726331"
static void ota_vectors(wire_t w)
{
    const struct { unsigned type; bool inbound; const char *line, *body; } vectors[] = {
        {11, true, OTA_LINE("fw_query", "00000000", "gd9CpGEUJ3NVIx70y6zfuQ=="), ""},
        {12, false, OTA_LINE("fw_info", "00000002", "mrVswd1ZF9MG5avovdDPgQBOcM6ES5CX5hirt7dyjyq0aK1nUkTk34crUrwgi8/RHTu02TPOQkNU6JtXGMsM"), "000900000003" SHA_ABC VER},
        {13, true, OTA_LINE("fw_begin", "00000001", "O3seEfk/47HQX5T5C5RuGEUzyevR+hqLQERP9yH+8YHRBdUyIXD5u9BUr9w8UbEsu9fDRZGm4KgYUueq9Diuna+B"), "0102030400000003" SHA_ABC "09" VER},
        {16, false, OTA_LINE("fw_status", "00000003", "RmQxqNZlUJppWQWRtEhxj7JQhHuiIWSKqHc="), "01020304010000000000"},
        {14, true, OTA_LINE("fw_data", "00000002", "+DsU1h9zEWoXRXJweLkTJ01w4ugviqMOcuVh"), "0102030400000000616263"},
        {16, false, OTA_LINE("fw_status", "00000004", "DKI26FF0yhhUc1jAsXAszvDzUgw4i/MjMYU="), "01020304020000000003"},
        {15, true, OTA_LINE("fw_end", "00000003", "alnkqpIynLurpyYDEeSSjfrH7uI="), "01020304"},
    };
    w.tcp_tx = 2;
    for (unsigned i = 0; i < sizeof vectors/sizeof *vectors; ++i) {
        uint8_t expected[72], record[256];
        size_t len = unhex(expected,vectors[i].body), n = strlen(vectors[i].line);
        if (vectors[i].inbound) {
            wire_frame_t f;
            assert(wire_read(&w,vectors[i].line,&f));
            assert(!f.sid && f.type == vectors[i].type && f.len == len && !memcmp(f.body,expected,len));
        } else {
            char line[256];
            assert(wire_write(&w,vectors[i].type,0,expected,len,line,sizeof line) == n);
            assert(!memcmp(line,vectors[i].line,n));
            assert(rec_put(record,sizeof record,2,(uint8_t *)line,n)==n+4);
            assert(record[0]==0xa5 && record[1]==2 && wire_get(record+2,2)==n);
            assert(!memcmp(record+4,vectors[i].line,n));
        }
    }
    char line[256];
    wire_frame_t frame;
    wire_t v = w;
    v.tcp_rx=2;
    memcpy(v.keys[1],v.keys[0],16); // Make tag/key valid too; only direction disqualifies this record.
    assert(!wire_read(&v,vectors[1].line,&frame)); // Valid ciphertext, wrong direction.
    uint8_t body[72];
    size_t n=unhex(body,vectors[1].body);
    v=w; body[1]=8;
    assert(!wire_write(&v,W_FW_INFO,0,body,n,line,sizeof line));
    v=w; n=unhex(body,"010203047f0000000000");
    assert(!wire_write(&v,W_FW_STATUS,0,body,n,line,sizeof line));
    v=w; n=unhex(body,"010203047f0300000000");
    assert(wire_write(&v,W_FW_STATUS,0,body,n,line,sizeof line));
    v=w; n=unhex(body,"010203047f0700000000");
    assert(wire_write(&v,W_FW_STATUS,0,body,n,line,sizeof line));
    v=w; n=unhex(body,"01020304030000000003");
    assert(wire_write(&v,W_FW_STATUS,0,body,n,line,sizeof line));
    puts("Wire OTA: seven exact vectors, outer frame, direction, length and phase checks");
}

#define REVERSE_LINE(name, seq, data) "{\"v\":1,\"type\":\"" name "\",\"sid\":\"4000000000000001\",\"seq\":\"" seq "\",\"data\":\"" data "\"}\n"
static void reject_reverse_record(wire_t w,const char *name,unsigned type,uint64_t sid,const uint8_t *body,size_t n)
{
    uint8_t aad[16]={'R','B',1,type}, nonce[12]={0}, enc[32], text[64];
    char line[150]; size_t len;
    wire_put(aad+4,8,sid);
    mbedtls_gcm_context g;
    mbedtls_gcm_init(&g);
    assert(!mbedtls_gcm_setkey(&g,MBEDTLS_CIPHER_ID_AES,w.keys[1],128));
    assert(!mbedtls_gcm_crypt_and_tag(&g,MBEDTLS_GCM_ENCRYPT,n,nonce,sizeof nonce,aad,sizeof aad,body,enc,16,enc+n));
    mbedtls_gcm_free(&g);
    assert(!mbedtls_base64_encode(text,sizeof text,&len,enc,n+16));
    assert(snprintf(line,sizeof line,"{\"v\":1,\"type\":\"%s\",\"sid\":\"%016llx\",\"seq\":\"00000000\",\"data\":\"%s\"}\n",
                    name,(unsigned long long)sid,(char *)text)>0);
    wire_frame_t f;
    assert(!wire_read(&w,line,&f) && !w.ready);
}

static void reverse_vectors(wire_t w)
{
    const struct { unsigned type, seq, length; const char *line,*body; } v[] = {
        {17,1,0x72,REVERSE_LINE("dial","00000001","EU4tJckP04JaF7J2Z5A311GGvFHk+FITHWseIw=="),"2b3730303030303030303030"},
        {18,2,0x69,REVERSE_LINE("dial_cancel","00000002","PVHyluKq9eO3JU2FCC7xXw=="),""},
        {19,3,0x70,REVERSE_LINE("dial_state","00000003","RmYyrNdlyL12+6lMbkqK2+0/LD7pOQ=="),"010000000000"},
        {19,4,0x70,REVERSE_LINE("dial_state","00000004","D6A07lBw8uwEB7uHDZwoPTt1B0qRHQ=="),"020001020304"},
        {19,5,0x70,REVERSE_LINE("dial_state","00000005","UuJJmMVDG+2bvThx5Ps4GM2qjso/vA=="),"040001020304"},
        {19,6,0x70,REVERSE_LINE("dial_state","00000006","2qlxW3HekTyzOd3UwqBDa0xxuVnI9A=="),"050001020304"},
        {19,6,0x70,REVERSE_LINE("dial_state","00000006","2qBxW3HetHYF78Qc3kyZ8xFRvlXTBw=="),"050901020304"},
        {19,4,0x70,REVERSE_LINE("dial_state","00000004","CKI17FN0zJG/Ki0HW/VVRub4LH9ybA=="),"050200000000"},
        {19,3,0x70,REVERSE_LINE("dial_state","00000003","OGQyrNdlh1J3djLxZYJE+uOOCPMVDw=="),"7f0200000000"},
    };
    uint64_t sid=UINT64_C(0x4000000000000001);
    for (unsigned i=0;i<sizeof v/sizeof *v;++i) {
        wire_t x=w; x.tcp_rx=x.tcp_tx=v[i].seq;
        uint8_t body[16], rec[150]; char line[150]; wire_frame_t f;
        size_t n=unhex(body,v[i].body);
        assert(strlen(v[i].line)==v[i].length);
        if(i<2) {
            assert(wire_read(&x,v[i].line,&f));
            assert(f.sid==sid && f.type==v[i].type && f.len==n && !memcmp(body,f.body,n));
            x=w; x.tcp_rx=v[i].seq;
            assert(!wire_read_mode(&x,v[i].line,&f,false));
            reject_reverse_record(w,i==0?"dial":"dial_cancel",v[i].type,i==0?1:0,body,n);
        } else {
            assert(wire_write(&x,v[i].type,sid,body,n,line,sizeof line)==v[i].length);
            assert(!strcmp(line,v[i].line));
            assert(rec_put(rec,sizeof rec,2,(uint8_t *)line,v[i].length)==v[i].length+4);
            assert(rec[0]==0xa5 && rec[1]==2 && wire_get(rec+2,2)==v[i].length);
        }
    }
    const char *bad[]={"010001020304","040000000000","030001020304","050a01020304"};
    for(unsigned i=0;i<sizeof bad/sizeof *bad;++i) {
        uint8_t body[6]; char line[150]; wire_t x=w;
        assert(!wire_write(&x,19,sid,body,unhex(body,bad[i]),line,sizeof line));
    }
    const uint8_t started[6]={1};
    reject_reverse_record(w,"dial_state",W_DIAL_STATE,sid,started,sizeof started);
    reject_reverse_record(w,"dial",W_DIAL,sid,started,sizeof started); // Structural length, not REFUSED alphabet.
    puts("Wire reverse: nine exact vectors, authenticated SID/direction/length negatives and phase checks");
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
    ota_vectors(w);
    reverse_vectors(w);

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
