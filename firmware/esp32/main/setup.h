#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#define SETUP_SIZE 38
#define SETUP_WINDOW_DEFAULT 6
#define SETUP_WINDOW_MAX 12
// Returns negotiated W, or 0 on invalid SETUP (key left untouched).
uint8_t setup_read(const uint8_t *body, size_t len, uint8_t key[32]);
