#include "ulaw.h"
#include <assert.h>
#include <stdio.h>

int main(void)
{
    const int16_t pcm[] = {0,8,100,1000,-1000,10000,-10000,32767,-32768};
    const uint8_t expected[] = {0xff,0xfe,0xf2,0xce,0x4e,0x9c,0x1c,0x80,0x00};
    for (unsigned i=0;i<sizeof expected;++i) assert(ulaw_encode(pcm[i])==expected[i]);
    assert(ulaw_decode(0xce)==988);
    for (unsigned i=0;i<256;++i) assert(ulaw_encode(ulaw_decode(i))==(i==0x7f?0xff:i));
    uint8_t le[320], encoded[160], back[320];
    for (unsigned i=0;i<160;++i) { le[2*i]=0x18; le[2*i+1]=0xfc; }
    ulaw_encode_frame(le,encoded);
    ulaw_decode_frame(encoded,back);
    for (unsigned i=0;i<160;++i) assert(encoded[i]==0x4e && back[2*i]==0x24 && back[2*i+1]==0xfc);
    puts("G.711: reference samples, LE frames and all 256 code points passed");
}
