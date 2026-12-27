#include "pcm.h"
#include "setup.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

static void check_evictions(unsigned frames)
{
    pcm_t p={0};
    uint8_t sample[WIRE_PCM];
    for (unsigned i=0;i<frames;++i) {
        memset(sample,i+1,sizeof sample);
        pcm_put(&p,i,sample);
    }
    assert(!p.resyncs && !p.late && p.overflow==frames-PCM_DEPTH && p.depth==PCM_DEPTH);
    assert(p.next==frames-PCM_DEPTH && p.prime_until==2*WIRE_PCM);
    for (unsigned i=0;i<2;++i) {
        pcm_sco(&p,sample,sizeof sample,true,0);
        assert(!sample[0]);
    }
    for (unsigned i=frames-PCM_DEPTH; i<frames; ++i) {
        pcm_sco(&p,sample,sizeof sample,true,0);
        for (unsigned j=0;j<sizeof sample;++j) assert(sample[j]==i+1);
    }
}

// Clock and grouping from the reviewer's phase sweep, in integer microseconds.
// A group arrives atomically before an SCO callback; each run lasts two minutes.
static double run(unsigned frames, unsigned phase, unsigned jitter, uint32_t seed)
{
    pcm_t p={0};
    unsigned slot=0, nominal=5000, due=nominal, silence=0, total=0;
    uint8_t input[WIRE_PCM], sco[120];
    memset(input,0x5a,sizeof input);
    for (unsigned now=phase;now<120000000;now+=7500) {
        while (due<=now) {
            for (unsigned i=0;i<frames;++i) {
                unsigned resyncs=p.resyncs, overflow=p.overflow;
                bool evict=p.depth==PCM_DEPTH && slot>=p.next;
                pcm_put(&p,slot++,input);
                // A new sender slot may still be late after playout advanced.
                // Only an actual overflow must preserve the playout timeline.
                assert(p.overflow-overflow==evict);
                if (evict) assert(p.resyncs==resyncs && p.depth==PCM_DEPTH);
            }
            nominal+=20000*frames;
            seed=seed*1664525u+1013904223u;
            due=nominal+seed%(jitter+1);
        }
        pcm_sco(&p,sco,sizeof sco,true,now/1000);
        for (unsigned i=0;i<sizeof sco;i+=2) {
            assert(sco[i]==sco[i+1] && (!sco[i] || sco[i]==0x5a));
            silence+=!sco[i];
            ++total;
        }
    }
    return 100.0*silence/total;
}

int main(void)
{
    bool ok=true;
    const unsigned jitter[]={0,5000,15000};
    for (unsigned frames=3;frames<=SETUP_WINDOW_MAX;++frames) {
        if (frames>=PCM_DEPTH) check_evictions(frames);
        unsigned dead=0, tests=0;
        double sum=0,worst=0;
        for (unsigned phase=0;phase<20000*frames;phase+=1250) {
            for (unsigned j=0;j<sizeof jitter/sizeof jitter[0];++j) for (uint32_t seed=1;seed<=3;++seed) {
                double f=run(frames,phase,jitter[j],seed);
                sum+=f;
                if (f>worst) worst=f;
                if (f==100.0) ++dead;
                ++tests;
            }
        }
        printf("PCM bursts %u/%ums: mean %.3f%%, worst %.3f%%, entirely silent %u/%u\n",
               frames,20*frames,sum/tests,worst,dead,tests);
        // On intentionally over-capacity periodic batches, missing/evicted
        // frames leave real silence; the criterion is no mute loop.
        ok &= !dead && (frames>6 || worst<=2.0);
    }
    fflush(stdout);
    assert(ok);
}
