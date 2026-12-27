#pragma once
#include <stdint.h>
#define ULAW_SAMPLES 160
uint8_t ulaw_encode(int16_t sample);
int16_t ulaw_decode(uint8_t code);
void ulaw_encode_frame(const uint8_t pcm[320], uint8_t codes[160]);
void ulaw_decode_frame(const uint8_t codes[160], uint8_t pcm[320]);
