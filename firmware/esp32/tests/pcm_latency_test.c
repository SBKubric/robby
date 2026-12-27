#include "pcm.h"
#include "setup.h"
#include <assert.h>
#include <stdio.h>

#define SECOND 1000000ULL
#define SCO 7500ULL
#define STALL_AT (20*SECOND)

typedef struct { uint64_t sum; unsigned n; } average_t;
typedef struct {
    average_t before, peak, end;
    unsigned recover, resync, late, trims;
    uint64_t silent, samples;
} result_t;

// Feed in-order frames after simulated transport (5 ms plus jitter). A stall
// holds only whole AUDIO records within the sender window; the rest never arrive.
static uint64_t capture(uint32_t frames, int ppm)
{
    return (uint64_t)((int64_t)frames*20000+(int64_t)frames*ppm/50);
}

static uint64_t arrival(uint32_t slot, unsigned frames, int ppm, unsigned jitter, uint32_t *rng)
{
    *rng=*rng*1664525u+1013904223u;
    return capture(slot+frames,ppm)+5000+*rng%(jitter+1);
}

static double ms(average_t a) { return a.n ? (double)a.sum/a.n/1000 : -1; }
static result_t play(unsigned seconds, unsigned phase, unsigned jitter, unsigned stall,
                     unsigned repeat, unsigned frames, int ppm, uint32_t seed, unsigned window)
{
    pcm_t p={.paired=frames==2};
    const uint64_t first_stall=STALL_AT+phase, after_stall=first_stall+stall;
    average_t bins[90]={0};
    result_t r={0};
    uint64_t last_stall=0;
    uint32_t slot=0, played=0;
    unsigned held=0;
    bool began=false;
    uint64_t nominal=arrival(slot,frames,ppm,jitter,&seed);
    for (uint64_t t=phase;t<seconds*SECOND;t+=SCO) {
        while (nominal<=t) {
            uint64_t from=first_stall;
            if (repeat && nominal>=from) from+=((nominal-from)/repeat)*repeat;
            bool paused=stall && nominal>=from && nominal<from+stall;
            if (paused && t<from+stall) break;
            if (paused && from!=last_stall) { held=0; last_stall=from; }
            bool deliver=!paused || held+frames<=window;
            if (paused) held+=frames;
            for (unsigned j=0;j<frames;++j,++slot) {
                if (!deliver) continue;
                uint16_t b[WIRE_PCM/2], marker=slot%30000+1;
                for (unsigned i=0;i<sizeof b/sizeof b[0];++i) b[i]=marker;
                pcm_put(&p,slot,(const uint8_t *)b);
            }
            nominal=arrival(slot,frames,ppm,jitter,&seed);
        }
        uint16_t b[60]={0};
        pcm_sco(&p,(uint8_t *)b,sizeof b,false,t/1000);
        for (unsigned i=0;i<sizeof b/sizeof b[0];++i) {
            if (began) ++r.samples;
            if (!b[i]) { if (began) ++r.silent; continue; }
            uint32_t s=(played/30000)*30000+b[i]-1;
            if (s+15000<played) s+=30000;
            if (began && s==played) continue;
            assert((!began || s>played) && s<slot);
            began=true;
            played=s;
            uint64_t at=t+125*i;
            uint64_t captured=capture(s+1,ppm);
            assert(at>=captured);
            uint64_t latency=at-captured;
            average_t a={latency,1};
            if (at>=5*SECOND && at<15*SECOND) { r.before.sum+=latency; ++r.before.n; }
            if (stall && at>=first_stall && (repeat || at<after_stall+SECOND) && latency>r.peak.sum) r.peak=a;
            if (at>=seconds*SECOND-5*SECOND) { r.end.sum+=latency; ++r.end.n; }
            if (stall && !repeat && at>=after_stall && (at-after_stall)/SECOND<90) {
                average_t *b=&bins[(at-after_stall)/SECOND];
                b->sum+=latency;
                ++b->n;
            }
        }
    }
    assert(began && r.before.n && r.end.n);
    if (stall && !repeat) {
        // First second from which all later complete seconds stay in range.
        for (unsigned i=0;i<90;++i) {
            double x=ms(bins[i])-ms(r.before);
            if (!bins[i].n || x < -25 || x > 25) r.recover=i+1;
        }
    }
    r.resync=p.resyncs;
    r.late=p.late;
    r.trims=p.trims;
    return r;
}

static double quiet(result_t r) { return r.silent*100.0/r.samples; }

static bool stalls(unsigned w)
{
    bool ok=true;
    for (unsigned stall=120000;stall<=160000;stall+=40000) {
        double before=0,peak=0,end=0,silence=0;
        unsigned back=0,n=0,trims=0;
        for (unsigned phase=0;phase<SCO;phase+=500) {
            result_t r=play(120,phase,5000,stall,0,1,0,17+phase,w);
            before+=ms(r.before); end+=ms(r.end);
            if (ms(r.peak)>peak) peak=ms(r.peak);
            if (r.recover>back) back=r.recover;
            if (quiet(r)>silence) silence=quiet(r);
            trims+=r.trims;
            ok &= r.recover<=60 && ms(r.end)>=ms(r.before)-25 && ms(r.end)<=ms(r.before)+25;
            ++n;
        }
        printf("PCM stall %u ms: base %.2f ms, peak %.2f ms, end %.2f ms, back <=%u s, worst silent %.4f%%, trims %u across %u runs\n",
               stall/1000,before/n,peak,end/n,back,silence,trims,n);
        ok &= trims>0;
    }
    return ok;
}

static bool healthy(unsigned w)
{
    unsigned trims=0, runs=0, resyncs=0;
    double worst=0;
    for (unsigned frames=1;frames<=2;++frames) for (unsigned phase=0;phase<SCO;phase+=500)
        for (unsigned jitter=0;jitter<=5000;jitter+=2500) {
            result_t r=play(3600,phase,jitter,0,0,frames,0,51+phase+frames,w);
            trims+=r.trims; resyncs+=r.resync; ++runs;
            if (quiet(r)>worst) worst=quiet(r);
        }
    printf("PCM healthy 60 min, frames 1/2: trims %u, resyncs %u, worst silent %.4f%% in %u runs\n",
           trims,resyncs,worst,runs);
    return !trims && !resyncs;
}

static bool drift_pairs(unsigned w)
{
    int ppm[]={-100,-40,-20,20,40,100};
    bool ok=true;
    for (unsigned j=0;j<sizeof ppm/sizeof ppm[0];++j) {
        double before=0,end=0,worst=0;
        unsigned trims=0,n=0,resyncs=0,late=0;
        for (unsigned phase=0;phase<SCO;phase+=1500) for (unsigned jitter=0;jitter<=10000;jitter+=10000) {
            result_t r=play(3600,phase,jitter,0,0,2,ppm[j],101+phase,w);
            before+=ms(r.before); end+=ms(r.end); trims+=r.trims; resyncs+=r.resync; late+=r.late; ++n;
            if (quiet(r)>worst) worst=quiet(r);
        }
        printf("PCM paired %+d ppm 60 min: base %.2f ms, end %.2f ms, worst silent %.5f%%, trims %.2f/run (%u runs), resyncs %u, late %u\n",
               ppm[j],before/n,end/n,worst,(double)trims/n,n,resyncs,late);
        ok &= worst<=0.5;
    }
    return ok;
}

static bool repeated(unsigned seconds,unsigned w)
{
    double before=0,peak=0,end=0,worst=0,mean=0;
    unsigned trims=0,n=0;
    for (unsigned phase=0;phase<SCO;phase+=1500) {
        result_t r=play(3600,phase,10000,120000,seconds*SECOND,1,0,44+phase,w);
        before+=ms(r.before); end+=ms(r.end); trims+=r.trims; mean+=quiet(r); ++n;
        if (ms(r.peak)>peak) peak=ms(r.peak);
        if (quiet(r)>worst) worst=quiet(r);
    }
    printf("PCM repeated 120 ms/%u s, 60 min: base %.2f ms, peak %.2f ms, end %.2f ms, silent %.5f%% (worst %.5f%%), trims %.2f/run (%u runs)\n",
           seconds,before/n,peak,end/n,mean/n,worst,(double)trims/n,n);
    // At 11/20 s we play with less reserve after a trim, so the next stall
    // can expose a longer gap. Keep the existing 10-s bound unchanged.
    return worst<=(seconds==10 ? 0.05 : 0.6) && (seconds==10 ? !trims : trims>0);
}

int main(void)
{
    bool ok=PCM_DEPTH==7;
    printf("PCM depth %u (required: 7)\n",PCM_DEPTH);
    const unsigned windows[]={SETUP_WINDOW_DEFAULT,9,SETUP_WINDOW_MAX};
    for (unsigned i=0;i<sizeof windows/sizeof *windows;++i) {
        unsigned w=windows[i];
        printf("PCM latency W=%u\n",w);
        ok &= stalls(w);
        result_t pair=play(3600,3000,0,0,0,2,40,1,w);
        printf("PCM paired +40 ppm, clean: silent %.3f ms/h\n",pair.silent/8.0);
        ok &= pair.silent==0;
        ok &= healthy(w);
        ok &= drift_pairs(w);
        ok &= repeated(10,w);
        ok &= repeated(11,w);
        ok &= repeated(20,w);
        fflush(stdout);
    }
    fflush(stdout);
    assert(ok);
}
