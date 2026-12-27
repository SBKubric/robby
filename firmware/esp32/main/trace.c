#include "trace.h"

#ifdef CONFIG_ROBBY_TRACE
#include <inttypes.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdio.h>
#include "esp_timer.h"
#ifdef ESP_PLATFORM
#include "driver/uart.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#endif

#define TRACE_CAPACITY 64

typedef struct {
    uint64_t ms;
    enum trace_tag tag;
    trace_values_t values;
} trace_record_t;

#define TAG_INFO(name, fields) [TRACE_##name] = {#name, fields},
static const struct { const char *name; unsigned fields; } tags[] = { ROBBY_TRACE_TAGS(TAG_INFO) };
#undef TAG_INFO

static trace_record_t ring[TRACE_CAPACITY];
static unsigned front, used;
#ifdef ESP_PLATFORM
static portMUX_TYPE mux = portMUX_INITIALIZER_UNLOCKED;
static bool try_ring(void) { return portTRY_ENTER_CRITICAL(&mux, portMUX_TRY_LOCK) == pdPASS; }
static void unlock_ring(void) { portEXIT_CRITICAL(&mux); }
#define TRACE_CORES configNUMBER_OF_CORES
#else
// The host radio fixture invokes callbacks and the consumer sequentially.
static bool try_ring(void) { return true; }
static void unlock_ring(void) { }
#define TRACE_CORES 1
#endif
static _Atomic uint32_t dropped[TRACE_CORES];
static uint32_t reported[TRACE_CORES]; // Consumer only; producers never exchange these counters.

static uint64_t trace_ms(void) { return (uint64_t)esp_timer_get_time() / 1000; }

static void count_drop(void)
{
#ifdef ESP_PLATFORM
    // Serialize only with this core's tasks. No inter-core lock or CAS retry.
    unsigned mask = portSET_INTERRUPT_MASK_FROM_ISR();
    unsigned core = xPortGetCoreID();
#else
    unsigned core = 0;
#endif
    uint32_t n = atomic_load_explicit(&dropped[core], memory_order_relaxed);
    atomic_store_explicit(&dropped[core], n + 1, memory_order_relaxed);
#ifdef ESP_PLATFORM
    portCLEAR_INTERRUPT_MASK_FROM_ISR(mask);
#endif
}

void trace_push(enum trace_tag tag, trace_values_t values)
{
    const uint64_t ms = trace_ms();
    if (!try_ring()) { count_drop(); return; }
    bool full = used == TRACE_CAPACITY;
    if (!full) ring[(front + used++) % TRACE_CAPACITY] = (trace_record_t){ms, tag, values};
    unlock_ring();
    if (full) count_drop();
}

static bool pop(trace_record_t *record)
{
    if (!try_ring()) return false;
    bool have = used != 0;
    if (have) {
        *record = ring[front];
        front = (front + 1) % TRACE_CAPACITY;
        --used;
    }
    unlock_ring();
    return have;
}

// Only the consumer formats or writes; the ring is not locked here.
static void write_record(const trace_record_t *record)
{
    char line[192]; // Timestamp, tag and seven signed 64-bit fields fit.
    unsigned offset = snprintf(line, sizeof line, "T %" PRIu64 " %s", record->ms, tags[record->tag].name);
    for (unsigned i = 0; i < tags[record->tag].fields; ++i)
        offset += snprintf(line+offset, sizeof line-offset, " %" PRId64, record->values.n[i]);
    line[offset++] = '\n';
#ifdef ESP_PLATFORM
    (void)uart_write_bytes(UART_NUM_0, line, offset);
#else
    (void)fwrite(line, 1, offset, stdout);
#endif
}

static void trace_drain(void)
{
    trace_record_t record;
    for (unsigned i = 0; i < TRACE_CAPACITY && pop(&record); ++i) write_record(&record);
    uint64_t lost = 0;
    for (unsigned i = 0; i < TRACE_CORES; ++i) {
        uint32_t total = atomic_load_explicit(&dropped[i], memory_order_relaxed);
        lost += (uint32_t)(total - reported[i]);
        reported[i] = total;
    }
    if (lost) write_record(&(trace_record_t){trace_ms(), TRACE_lost, {{(int64_t)lost}}});
}

#ifdef ESP_PLATFORM
static void trace_worker(void *arg)
{
    (void)arg;
    for (;;) {
        trace_drain();
        vTaskDelay(pdMS_TO_TICKS(20));
    }
}

void trace_start(void)
{
    // Application-only TX console; IDF/bootloader consoles remain disabled.
    const uart_config_t uart = {.baud_rate = CONFIG_ROBBY_TRACE_UART_BAUDRATE,
        .data_bits = UART_DATA_8_BITS, .parity = UART_PARITY_DISABLE, .stop_bits = UART_STOP_BITS_1,
        .flow_ctrl = UART_HW_FLOWCTRL_DISABLE, .source_clk = UART_SCLK_DEFAULT};
    if (uart_param_config(UART_NUM_0, &uart) != ESP_OK ||
        uart_set_pin(UART_NUM_0, 1, UART_PIN_NO_CHANGE, UART_PIN_NO_CHANGE, UART_PIN_NO_CHANGE) != ESP_OK ||
        uart_driver_install(UART_NUM_0, 256, 0, 0, NULL, 0) != ESP_OK) return;
    if (xTaskCreate(trace_worker, "robby_trace", 3072, NULL, tskIDLE_PRIORITY, NULL) != pdPASS)
        (void)uart_driver_delete(UART_NUM_0);
}
#endif
#endif
