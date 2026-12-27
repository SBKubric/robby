#include "ulaw.h"

uint8_t ulaw_encode(int16_t sample)
{
    int magnitude = sample < 0 ? -(int)sample : sample;
    if (magnitude > 32635) magnitude = 32635;
    magnitude += 132;
    unsigned segment = 0;
    for (unsigned end = 255; (unsigned)magnitude > end; end = (end << 1) | 1) ++segment;
    unsigned code = (segment << 4) | ((magnitude >> (segment + 3)) & 15);
    return code ^ (sample < 0 ? 0x7f : 0xff);
}

int16_t ulaw_decode(uint8_t code)
{
    unsigned bits = code ^ 0xff;
    int magnitude = (((bits & 15) * 8 + 132) << ((bits >> 4) & 7)) - 132;
    return bits & 0x80 ? -magnitude : magnitude;
}

void ulaw_encode_frame(const uint8_t pcm[320], uint8_t codes[160])
{
    for (unsigned i = 0; i < ULAW_SAMPLES; ++i) {
        unsigned u = pcm[2*i] | ((unsigned)pcm[2*i+1] << 8);
        codes[i] = ulaw_encode(u < 32768 ? (int)u : (int)u - 65536);
    }
}

void ulaw_decode_frame(const uint8_t codes[160], uint8_t pcm[320])
{
    for (unsigned i = 0; i < ULAW_SAMPLES; ++i) {
        uint16_t u = (uint16_t)ulaw_decode(codes[i]);
        pcm[2*i] = u;
        pcm[2*i+1] = u >> 8;
    }
}
