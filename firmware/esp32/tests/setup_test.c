#include "setup.h"
#include "rec.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

int main(void)
{
    const uint8_t vector[] = {0xa5,1,0,38,'R','B','Y','2',2,0,
        0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20,21,22,23,24,25,26,27,28,29,30,31};
    uint8_t key[32], body[39];
    memcpy(body,vector+4,38);
    assert(setup_read(body,38,key)==6 && !memcmp(key,vector+10,32));
    assert(!setup_read(body,37,key) && !setup_read(body,39,key));
    body[3]='1'; assert(!setup_read(body,38,key)); body[3]='2';
    body[4]=1; assert(!setup_read(body,38,key)); body[4]=2;
    for (unsigned flag=1;flag<=UINT8_MAX;++flag) {
        memset(key,0xff,sizeof key);
        body[5]=flag;
        unsigned w=setup_read(body,38,key);
        unsigned low = flag & 0x7f;
        assert(w==(!low ? 6 : low>=6 && low<=12 ? low : 0));
        if (w) assert(!memcmp(key,vector+10,32));
        else for (unsigned i=0;i<32;++i) assert(key[i]==0xff);
    }
    uint8_t frame[42];
    assert(rec_put(frame,sizeof frame,1,vector+4,38)==sizeof vector && !memcmp(frame,vector,sizeof vector));
    puts("SETUP: exact RBY2 vector, rejects RBY1, flags, version and lengths");
}
