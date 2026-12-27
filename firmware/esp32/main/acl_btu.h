#pragma once
#include <stdbool.h>
#include <stdint.h>

bool acl_btu_post(void (*work)(void *));
// BTU only. Recheck actual link mode before requesting ACTIVE (one-shot).
void acl_btu_exit_sniff(uint8_t *peer);