#include <assert.h>
#include <stdio.h>
#include <string.h>
#include "pcm.h"

static void output_is(pcm_t *p, uint8_t expected)
{
    uint8_t b[WIRE_PCM];
    pcm_sco(p,b,sizeof b,true,0);
    for (unsigned i=0;i<sizeof b;++i) assert(b[i]==expected);
}

static void capture_age(void)
{
    pcm_t p={0};
    uint8_t frame[WIRE_PCM]={0};
    uint32_t slot;
    pcm_sco(&p,frame,sizeof frame,true,25);
    pcm_sco(&p,frame,sizeof frame,true,45);
    pcm_sco(&p,frame,0,true,1024);
    assert(p.input_count==2);
    pcm_sco(&p,frame,0,true,1025);
    assert(p.input_count==1 && p.input_slot[0]==1 && p.produced==2);
    pcm_sco(&p,frame,0,true,1025);
    assert(p.input_count==1); // Not a drain.
    // Ordinary overflow doesn't restart the second: the queue stayed nonempty.
    pcm_sco(&p,frame,sizeof frame,true,1500);
    pcm_sco(&p,frame,sizeof frame,true,1700);
    assert(p.input_count==2 && p.input_slot[0]==2);
    assert(pcm_take(&p,1,&slot,NULL,2025)==1 && slot==3 && !p.input_count);
    pcm_sco(&p,frame,sizeof frame,true,4000);
    assert(pcm_take(&p,1,&slot,NULL,4999)==1 && slot==4); // Empty → fresh start.
    pcm_sco(&p,frame,sizeof frame,true,5000);
    assert(!pcm_take(&p,1,&slot,NULL,7000));
}

static void late_history(const uint8_t input[WIRE_PCM])
{
    pcm_t p={0};
    pcm_put(&p,30,input);
    pcm_put(&p,1,input); pcm_put(&p,31,input);
    pcm_put(&p,2,input); pcm_put(&p,32,input);
    pcm_put(&p,3,input);
    assert(p.resyncs==1 && p.late==3 && p.depth==1 && p.next==3);
    // History is cleared by resync, even though the triggering frame was late.
    pcm_put(&p,0,input); pcm_put(&p,1,input);
    assert(p.resyncs==1 && p.late==5);

    pcm_clear(&p);
    pcm_put(&p,30,input);
    pcm_put(&p,1,input);
    for (unsigned i=31;i<38;++i) pcm_put(&p,i,input); // Good arrivals age out the first late.
    pcm_put(&p,2,input); pcm_put(&p,3,input);
    assert(!p.resyncs && p.late==3);
    pcm_put(&p,4,input);
    assert(p.resyncs==1 && p.late==4);
}

static void trim_period(const uint8_t input[WIRE_PCM])
{
    pcm_t p={0};
    for (unsigned i=0;i<4;++i) pcm_put(&p,i,input);
    output_is(&p,0); output_is(&p,0);
    for (unsigned i=0;i<499;++i) {
        output_is(&p,0x47);
        pcm_put(&p,i+4,input);
    }
    assert(!p.trims && p.next==499 && p.depth==4);
    output_is(&p,0x47);
    assert(p.trims==1 && p.next==501 && p.depth==2 && !p.overflow && !p.late);
    pcm_put(&p,503,input);
    output_is(&p,0x47); // Reserve below the threshold; no accumulated time.
    pcm_put(&p,504,input); pcm_put(&p,505,input);
    for (unsigned i=0;i<499;++i) {
        output_is(&p,0x47);
        pcm_put(&p,506+i,input);
    }
    assert(p.trims==1);
    output_is(&p,0x47);
    assert(p.trims==2 && p.depth==2);
}

int main(void)
{
    pcm_t p={0};
    uint8_t input[WIRE_PCM], up[2][WIRE_PCM], zero[WIRE_PCM]={0};
    uint32_t slot;
    memset(input,0x5a,sizeof input);
    pcm_sco(&p,input,120,false,0);
    assert(!memcmp(input,zero,120) && !pcm_take(&p,1,&slot,up,0));
    memset(input,0x31,sizeof input);
    pcm_sco(&p,input,200,false,0);
    assert(pcm_take(&p,1,&slot,up,0)==1 && slot==0 && up[0][119]==0x5a && up[0][120]==0x31);
    pcm_clear(&p);
    memset(input,0x42,sizeof input);
    pcm_put(&p,0,input);
    output_is(&p,0);
    assert(!p.started && p.silence==1);
    pcm_put(&p,2,input);
    output_is(&p,0);
    output_is(&p,0x42);
    output_is(&p,0);
    output_is(&p,0x42);
    pcm_put(&p,1,input); // Past playout position; does not reappear.
    output_is(&p,0);
    assert(p.silence==4 && !p.resyncs && p.late==1);
    assert(pcm_take(&p,1,&slot,up,0)==1 && slot==4);
    assert(pcm_take(&p,1,&slot,up,0)==1 && slot==5);

    pcm_clear(&p);
    for (unsigned i=0;i<PCM_DEPTH+2;++i) {
        memset(input,0x40+i,sizeof input);
        pcm_put(&p,i,input);
    }
    assert(p.next==2 && !p.started && !p.resyncs && p.depth==PCM_DEPTH && p.overflow==2);
    assert(p.prime_until==2*WIRE_PCM);
    output_is(&p,0); output_is(&p,0);
    output_is(&p,0x42);
    // Another overflow while already running must preserve the other frames.
    for (unsigned i=PCM_DEPTH+2;i<PCM_DEPTH+4;++i) {
        memset(input,0x40+i,sizeof input);
        pcm_put(&p,i,input);
    }
    assert(p.next==4 && p.started && !p.resyncs && p.depth==PCM_DEPTH && p.overflow==3);
    for (unsigned i=4;i<PCM_DEPTH+4;++i) output_is(&p,0x40+i);
    memset(input,0x47,sizeof input);
    pcm_put(&p,0,input); pcm_put(&p,1,input); pcm_put(&p,2,input);
    assert(p.late==3 && p.resyncs==1 && !p.started && p.next==2 && p.depth==1);
    output_is(&p,0);
    pcm_put(&p,3,input);
    output_is(&p,0); output_is(&p,0x47); output_is(&p,0x47);
    for (unsigned i=0;i<3;++i) output_is(&p,0);
    assert(p.resyncs==2 && !p.anchored && p.overflow==3);
    pcm_put(&p,42,input); pcm_put(&p,43,input);
    output_is(&p,0); output_is(&p,0);
    uint8_t output[WIRE_PCM];
    pcm_sco(&p,output,sizeof output,true,0);
    assert(output[WIRE_PCM-1]==0x47 && p.next==43);
    pcm_clear(&p);
    assert(!pcm_take(&p,1,&slot,up,0));
    pcm_put(&p,0,input);
    for (unsigned i=2;i<=PCM_DEPTH+1;++i) pcm_put(&p,i,input);
    assert(p.overflow==1 && p.next==1 && p.depth==PCM_DEPTH);
    output_is(&p,0); output_is(&p,0); // Startup reserve.
    output_is(&p,0); output_is(&p,0x47); // Slot 1 is still a gap, then slot 2.
    capture_age();
    late_history(input);
    trim_period(input);
    puts("PCM: warmup silence, overflow evicts oldest without rebuffering, gaps, resync, 1s capture retirement");
}
