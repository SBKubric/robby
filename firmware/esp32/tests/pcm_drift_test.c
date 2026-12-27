#include "pcm.h"
#include <assert.h>
#include <inttypes.h>
#include <stdio.h>
#include <string.h>

#define MS 1000000ULL
#define STEP (7500*1000ULL)
#define FRAME (20*MS)

static bool drift(int ppm, unsigned shift_ms)
{
    pcm_t p={0};
    const uint64_t shift_at=60000*MS, end=(shift_ms?120000ULL:3600000ULL)*MS;
    const uint64_t source_period=(uint64_t)((int64_t)FRAME+20*ppm);
    uint8_t input[WIRE_PCM], sco[120];
    memset(input,0x5a,sizeof input);
    uint32_t slot=0, random=1;
    uint64_t arrival=10*MS, silence=0, run=0, longest=0, recover=0, good=0, good_since=0;
    bool began=false, after_gap=false;
    for (uint64_t now=3*MS;now<end;now+=STEP) {
        while (arrival<=now) {
            pcm_put(&p,slot++,input);
            uint64_t t=slot*source_period;
            random=random*1664525u+1013904223u;
            uint64_t next=t+10*MS+(shift_ms?random%(15*MS):0)+(t>=shift_at?shift_ms*MS:0);
            if (next>arrival) arrival=next;
        }
        memset(sco,0,sizeof sco);
        pcm_sco(&p,sco,sizeof sco,false,now/MS);
        for (unsigned i=0;i<sizeof sco;i+=2) {
            uint64_t at=now+i*62500ULL;
            if (sco[i]==0x5a && sco[i+1]==0x5a) {
                began=true;
                if (after_gap && !recover) {
                    if (!good++) good_since=at;
                    if (good==480) recover=good_since-shift_at; // First sustained 60 ms.
                }
                run=0;
            } else if (began) {
                assert(!sco[i] && !sco[i+1]);
                ++silence;
                good=0;
                if (++run>longest) longest=run;
                if (at>=shift_at && shift_ms) after_gap=true;
            }
        }
    }
    printf("PCM %+d ppm step %ums: silence %.3fms, max %.3fms, recovery %.3fms, resync=%u late=%u\n",
           ppm,shift_ms,silence/8.0,longest/8.0,recover/(double)MS,p.resyncs,p.late);
    if (shift_ms) return began && after_gap && recover && recover<=200*MS;
    return began && longest<=800 && p.resyncs<=32 && silence<=((uint64_t)p.resyncs*5+2)*160;
}

int main(void)
{
    bool ok=true;
    const int ppms[]={-100,-40,-20,20,40,100};
    for (unsigned i=0;i<sizeof ppms/sizeof ppms[0];++i) ok &= drift(ppms[i],0);
    ok &= drift(0,40);
    ok &= drift(0,100);
    fflush(stdout);
    assert(ok);
}
