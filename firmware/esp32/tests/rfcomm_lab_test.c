#include "rfcomm_lab.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

static rf_run_t a, b;
static const rf_params_t params = {.run=1,.mode=1,.period=20,.a_size=40,.m_size=40,.window=1};
static uint8_t out[RF_MAX_RECORD];
static const uint8_t run[] = {0xa5,0x71,0,16,'R','B','Y','L',1,1,0,1,0,20,0,204,0,204,8,0};
static const uint8_t ack[] = {0xa5,0x72,0,8,0,1,0,1,0,120,0,1};
static const uint8_t data[] = {0xa5,0x73,0,36,0,1,0,0,0,0,0,5,0,0,3,0xe8,0,0,0,4,0,0,3,0x84,0,7,0,0,5,6,7,8,9,10,11,12,13,14,15,16};
static const uint8_t stop[] = {0xa5,0x74,0,2,0,1};

static void framing(void)
{
    uint8_t scratch[RF_MAX_RECORD-REC_HEADER];
    rec_reader_t r = {.check=rf_record_size, .body=scratch, .capacity=sizeof scratch};
    rec_view_t v;
    for (unsigned i=0; i<sizeof run; ++i) {
        const uint8_t *p=run+i; size_t n=1;
        assert(rec_feed(&r,&p,&n,&v)==(i+1==sizeof run? REC_RECORD:REC_MORE) && !n);
    }
    rf_params_t x;
    assert(v.type==RF_RUN && rf_params_read(v.body,&x) && x.run==1 && x.mode==1 && x.period==20 && x.a_size==204 && x.m_size==204 && x.window==8 && !x.flags);
    assert(rec_put(out,sizeof out,RF_RUN,v.body,v.len)==sizeof run && !memcmp(out,run,sizeof run));
    uint8_t merged[sizeof ack+sizeof data+sizeof stop];
    memcpy(merged,ack,sizeof ack); memcpy(merged+sizeof ack,data,sizeof data); memcpy(merged+sizeof ack+sizeof data,stop,sizeof stop);
    const uint8_t *p=merged; size_t n=sizeof merged;
    assert(rec_feed(&r,&p,&n,&v)==REC_RECORD && v.type==RF_ACK);
    assert(rec_feed(&r,&p,&n,&v)==REC_RECORD && v.type==RF_DATA);
    assert(rec_feed(&r,&p,&n,&v)==REC_RECORD && v.type==RF_STOP && !n && rec_u16(v.body)==1);
    assert(rec_put(out,sizeof out,RF_STOP,v.body,v.len)==sizeof stop && !memcmp(out,stop,sizeof stop));
    const uint8_t malformed[][4]={{0,0x71,0,16},{0xa5,0x7f,0,3},{0xa5,0x73,0,35}, {0xa5,0x73,3,0xd1},{0xa5,0x74,0,3}};
    for (unsigned i=0;i<sizeof malformed/sizeof *malformed;++i) {
        rec_reset(&r); p=malformed[i]; n=4;
        assert(rec_feed(&r,&p,&n,&v)==REC_ERROR);
        p=run;n=sizeof run;
        assert(rec_feed(&r,&p,&n,&v)==REC_ERROR);
    }
    assert(rf_ack(out,1,0,1,120,0)==sizeof ack && !memcmp(out,ack,sizeof ack));
    rf_begin(&a,&params,100); a.tx_seq=5; a.rx_next=5; a.rx_echo_t=900; a.rx_echo_at=993;
    assert(rf_data(out,&a,1000)==sizeof data && !memcmp(out,data,sizeof data));
}

static void parameters(void)
{
    uint8_t t[16]; memcpy(t,run+4,16);
    rf_params_t p;
    t[5]=0xff; t[15]=1;
    rec_put_u16(t+8,10); rec_put_u16(t+10,980); rec_put_u16(t+12,40); t[14]=16;
    assert(rf_params_read(t,&p) && p.flags==1 && p.mode==255);
    rec_put_u16(t+8,1000); assert(rf_params_read(t,&p));
    rec_put_u16(t+8,1001); assert(!rf_params_read(t,&p));
    rec_put_u16(t+8,9); assert(!rf_params_read(t,&p)); rec_put_u16(t+8,10);
    rec_put_u16(t+10,981); assert(!rf_params_read(t,&p)); rec_put_u16(t+10,980);
    rec_put_u16(t+12,39); assert(!rf_params_read(t,&p)); rec_put_u16(t+12,40);
    t[14]=0; assert(!rf_params_read(t,&p)); t[14]=17; assert(!rf_params_read(t,&p)); t[14]=1;
    t[15]=2; assert(!rf_params_read(t,&p)); t[15]=0;
    t[4]=2; assert(!rf_params_read(t,&p)); t[4]=1;
    rec_put_u16(t+6,0); assert(!rf_params_read(t,&p));
}

static void slots_and_echo(void)
{
    rf_begin(&a,&params,100); rf_begin(&b,&params,100);
    assert(rf_slot(&a,100,false) && rf_slot(&b,100,false));
    uint8_t x[RF_MAX_RECORD],y[RF_MAX_RECORD];
    rf_data(x,&a,100); rf_data(y,&b,100);
    rf_sent(&a,RF_DATA,100); rf_sent(&b,RF_DATA,100);
    assert(!rf_slot(&a,120,true) && a.skip_busy==1 && !a.skip_win);
    assert(!rf_slot(&a,146,false) && a.skip_win==1 && a.next_slot==160);
    assert(!rf_slot(&a,195,false) && a.skip_busy==2 && a.skip_win==2 && a.next_slot==200);
    x[5]=2;
    assert(rf_rx(&b,RF_DATA,x+4,36,105) && !b.records);
    x[5]=1;
    assert(rf_rx(&b,RF_DATA,x+4,36,105) && rf_rx(&a,RF_DATA,y+4,36,105));
    assert(!rf_echo_due(&a,199) && rf_echo_due(&a,200) && rf_echo_due(&b,200));
    assert(!rf_slot(&a,200,false) && !rf_slot(&b,200,false));
    assert(rf_echo(x,&a)==10 && rf_echo(y,&b)==10);
    rf_sent(&a,RF_ECHO,200); rf_sent(&b,RF_ECHO,200);
    assert(rf_rx(&b,RF_ECHO,x+4,6,201) && rf_rx(&a,RF_ECHO,y+4,6,201));
    assert(!rf_echo_due(&b,400) && !a.rtt.n && rf_slot(&a,220,false) && rf_slot(&b,220,false));
}

static void metrics(void)
{
    rf_begin(&a,&params,1000);
    rf_begin(&b,&params,1000);
    for(unsigned i=0;i<4;++i) {
        uint32_t t=1000+20*i;
        rf_sent(&a,RF_DATA,t);
        b.rx_next=i+1; b.rx_echo_t=t; b.rx_echo_at=t+5;
        rf_data(out,&b,t+12); rf_sent(&b,RF_DATA,t+12);
        assert(rf_rx(&a,RF_DATA,out+4,36,t+20+i*10));
    }
    assert(a.records==4 && a.bytes==160 && !a.bad && a.gap_max==30);
    assert(a.rtt.n==4 && rf_percentile(&a.rtt,50)==25 && rf_percentile(&a.rtt,95)==45 && rf_percentile(&a.rtt,99)==45 && a.rtt_max==43);
    assert(rf_percentile(&a.qd,95)==30 && rf_percentile(&a.qd,99)==30);
    // Repeat the echo in a new DATA: one RTT per new echo sequence.
    rf_data(out,&b,30980); rf_sent(&b,RF_DATA,30980);
    assert(rf_rx(&a,RF_DATA,out+4,36,31020) && a.rtt.n==4);
    rf_data(out,&b,31041); out[39]^=1;
    assert(rf_rx(&a,RF_DATA,out+4,36,31061) && a.bad==1);
    const uint8_t stats[] = {0xa5,0x76,0,52,0,1,1,0,0,0,0,100,0,0,0,4,0,0,0,3,0,0,0,2,0,0,0,4,0,0,0,160,0,0,0,30,0,30,0,30,0,25,0,45,0,45,0,43,0,0,0,9,0,0,0,8};
    a.records=4; a.bytes=160; a.gap_max=30; a.skip_win=3; a.skip_busy=2;
    assert(rf_stats(out,&a,1100,9,8)==sizeof stats && !memcmp(out,stats,sizeof stats));
    assert(a.qd.n==6 && a.qd.hist[0]>=2); // An expired minimum cannot pin QD forever.
}

static void independent_wrapping_clocks(void)
{
    rf_begin(&a,&params,UINT32_MAX-10);
    rf_begin(&b,&params,0x7ffffff0u);
    assert(rf_slot(&a,UINT32_MAX-10,false));
    assert(!rf_slot(&a,8,false) && rf_slot(&a,9,false));
    // The skew itself crosses the signed half-range by 6 ms. QD still has
    // to see a positive 6 ms increase, not a ~24-day negative jump.
    rf_data(out,&b,0x7ffffff4u);
    rf_sent(&b,RF_DATA,0x7ffffff4u);
    assert(rf_rx(&a,RF_DATA,out+4,36,0xfffffff1u));
    rf_data(out,&b,0x80000008u);
    assert(rf_rx(&a,RF_DATA,out+4,36,11));
    assert(!a.bad && a.gap_max==26 && rf_percentile(&a.qd,95)==10);
}

int main(void)
{
    framing(); parameters(); slots_and_echo(); metrics(); independent_wrapping_clocks();
    puts("RFCOMM lab: framing, shared vectors, RUN bounds, fixed slots, duplex ECHO, RTT/QD and STATS passed");
}
