#include "acl_btu.h"
#include "stack/btm_api.h"
#include "stack/btu.h"
#include "trace.h"

bool acl_btu_post(void (*work)(void *))
{
    osi_thread_t *thread = btu_get_current_thread();
    return thread && osi_thread_post(thread, work, NULL, 0, 0);
}

void acl_btu_exit_sniff(uint8_t *peer)
{
    tBTM_PM_MODE mode;
    tBTM_STATUS status = BTM_ReadPowerMode(peer, &mode);
    if (status != BTM_SUCCESS) {
        TRACE(acl_wake, status);
        return;
    }
    if (mode != BTM_PM_MD_SNIFF) return;
    tBTM_PM_PWR_MD active = {.mode = BTM_PM_MD_ACTIVE | BTM_PM_MD_FORCE};
    TRACE(acl_wake, BTM_SetPowerMode(BTM_PM_SET_ONLY_ID, peer, &active));
}