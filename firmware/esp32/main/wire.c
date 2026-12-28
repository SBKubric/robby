#include "wire.h"
#include <inttypes.h>
#include <stdio.h>
#include <string.h>
#include "mbedtls/base64.h"
#include "mbedtls/constant_time.h"
#include "mbedtls/gcm.h"
#include "mbedtls/hkdf.h"
#include "mbedtls/md.h"
#include "mbedtls/platform_util.h"

#define TAG 16
#define B64(n) (((n)+2)/3*4)
#define V1 "{\"v\":1,\"type\":\""
static const char *const names[] = {NULL,"hfp","call","ack","error","answer","hangup","audio_start","audio_stop","ping","check",
    "fw_query","fw_info","fw_begin","fw_data","fw_end","fw_status","dial","dial_cancel","dial_state"};

static bool dial_state(const uint8_t *body)
{
    unsigned phase=body[0], code=body[1];
    bool token=wire_get(body+2,4)!=0;
    switch (phase) {
    case 1: return !code && !token;
    case 2: case 4: return !code && token;
    case 5: return code<=9;
    case 0x7f: return code>=1 && code<=5 && !token;
    default: return false;
    }
}

static bool ota_length(enum wire_type type, size_t n)
{
    switch (type) {
    case W_FW_QUERY: return n == 0;
    case W_FW_INFO: return n >= 39 && n <= 69;
    case W_FW_BEGIN: return n >= 42 && n <= 72;
    case W_FW_DATA: return n >= 9 && n <= 520;
    case W_FW_END: return n == 4;
    case W_FW_STATUS: return n == 10;
    default: return false;
    }
}
enum { TCP_OUT, TCP_IN, UDP_OUT, UDP_IN };

uint64_t wire_get(const uint8_t *b, size_t n)
{
    uint64_t x = 0;
    for (size_t i = 0; i < n; ++i) x = (x << 8) | b[i];
    return x;
}

void wire_put(uint8_t *b, size_t n, uint64_t x)
{
    while (n) { b[--n] = x; x >>= 8; }
}

void wire_clear(wire_t *w) { mbedtls_platform_zeroize(w, sizeof *w); }

static bool prefix(const char **s, const char *expected)
{
    size_t n = strlen(expected);
    if (strncmp(*s, expected, n)) return false;
    *s += n;
    return true;
}

static bool b64(const uint8_t *data, size_t len, char *out, size_t cap)
{
    size_t used;
    return mbedtls_base64_encode((uint8_t *)out, cap, &used, data, len) == 0;
}

static bool unb64(const char **p, uint8_t *out, size_t cap, size_t *len)
{
    const char *s = *p;
    const char *end = strchr(s, '"');
    if (!end || end == s) return false;
    size_t n = (size_t)(end - s);
    if (n > B64(cap) || n % 4) return false;
    unsigned last = 0, pad = 0;
    for (size_t i = 0; i < n; ++i) {
        unsigned c = (unsigned char)s[i];
        if (c == '=') { if (i < n-2) return false; ++pad; continue; }
        if (pad) return false;
        if (c >= 'A' && c <= 'Z') last = c-'A';
        else if (c >= 'a' && c <= 'z') last = c-'a'+26;
        else if (c >= '0' && c <= '9') last = c-'0'+52;
        else if (c == '+') last = 62;
        else if (c == '/') last = 63;
        else return false;
    }
    if ((pad == 2 && (last & 15)) || (pad == 1 && (last & 3))) return false;
    if (mbedtls_base64_decode(out, cap, len, (const uint8_t *)s, n)) return false;
    *p = end + 1;
    return true;
}

static size_t formatted(int n, size_t cap)
{
    return n > 0 && (size_t)n < cap && n <= WIRE_LINE ? (size_t)n : 0;
}

size_t wire_hello(const uint8_t c[32], char *out, size_t cap)
{
    char text[45];
    if (!b64(c, 32, text, sizeof text)) return 0;
    return formatted(snprintf(out, cap, V1"hello\",\"nonce\":\"%s\"}\n", text), cap);
}

size_t wire_finish(wire_t *w, const uint8_t key[32], const uint8_t c[32],
                   const char *challenge, char *out, size_t cap)
{
    static const char label[] = "robby-module/handshake";
    static const char *const infos[] = {"robby-module/v1/tcp/c2s", "robby-module/v1/tcp/s2c",
                                       "robby-module/v1/udp/c2s", "robby-module/v1/udp/s2c"};
    uint8_t t[sizeof label + 65], proof[32], want[32];
    uint8_t *salt = t + sizeof label;
    size_t n, result = 0;
    char text[45];
    const mbedtls_md_info_t *md = mbedtls_md_info_from_type(MBEDTLS_MD_SHA256);
    wire_clear(w);
    if (!md || !prefix(&challenge, V1"challenge\",\"nonce\":\"") ||
        !unb64(&challenge, salt+32, 32, &n) || n != 32 ||
        !prefix(&challenge, ",\"proof\":\"") || !unb64(&challenge, proof, 32, &n) ||
        n != 32 || strcmp(challenge, "}\n")) goto done;
    memcpy(t, label, sizeof label - 1);
    t[sizeof label - 1] = 1;
    memcpy(salt, c, 32);
    t[sizeof t - 1] = 1;
    if (mbedtls_md_hmac(md, key, 32, t, sizeof t, want) || mbedtls_ct_memcmp(proof, want, 32)) goto done;
    t[sizeof t - 1] = 2;
    if (mbedtls_md_hmac(md, key, 32, t, sizeof t, proof) || !b64(proof, 32, text, sizeof text)) goto done;
    for (unsigned i = 0; i < 4; ++i) {
        if (mbedtls_hkdf(md, salt, 64, key, 32, (const uint8_t *)infos[i], strlen(infos[i]), w->keys[i], 16)) goto done;
    }
    result = formatted(snprintf(out, cap, V1"finish\",\"proof\":\"%s\"}\n", text), cap);
done:
    mbedtls_platform_zeroize(t, sizeof t);
    mbedtls_platform_zeroize(proof, sizeof proof);
    mbedtls_platform_zeroize(want, sizeof want);
    mbedtls_platform_zeroize(text, sizeof text);
    if (result) w->ready = true;
    else wire_clear(w);
    return result;
}

static void header(uint8_t *aad, uint8_t type, uint64_t sid, uint32_t seq)
{
    aad[0] = 0x52; aad[1] = 0x42; aad[2] = 1; aad[3] = type;
    wire_put(aad+4, 8, sid); wire_put(aad+12, 4, seq);
}

static bool gcm(const uint8_t key[16], bool encrypt, const uint8_t *aad, size_t aadlen,
                const uint8_t *in, size_t n, uint8_t *out)
{
    uint8_t nonce[12] = {0};
    memcpy(nonce+8, aad+12, 4);
    mbedtls_gcm_context g;
    mbedtls_gcm_init(&g);
    int rc = mbedtls_gcm_setkey(&g, MBEDTLS_CIPHER_ID_AES, key, 128);
    if (!rc) {
        if (encrypt) rc = mbedtls_gcm_crypt_and_tag(&g, MBEDTLS_GCM_ENCRYPT, n,
            nonce, sizeof nonce, aad, aadlen, in, out, TAG, out+n);
        else rc = mbedtls_gcm_auth_decrypt(&g, n, nonce, sizeof nonce, aad, aadlen,
                                          in+n, TAG, in, out);
    }
    mbedtls_gcm_free(&g);
    return rc == 0;
}

size_t wire_write(wire_t *w, enum wire_type type, uint64_t sid,
                  const uint8_t *body, size_t len, char *out, size_t cap)
{
    if (!w->ready) return 0;
    if (w->tcp_tx > UINT32_MAX || sid > INT64_MAX || len > WIRE_BODY || (len && !body)) goto fail;
    if (wire_firmware(type)) {
        if (sid || (type != W_FW_INFO && type != W_FW_STATUS) || !ota_length(type, len)) goto fail;
        if (type == W_FW_INFO && (body[0] || body[1] != len-38)) goto fail;
        if (type == W_FW_STATUS) {
            uint32_t next = wire_get(body+6,4);
            if (!wire_get(body,4)) goto fail;
            if (body[4] == 0x7f) {
                if (next || (!body[5] || (body[5] > 8 && body[5] != 10))) goto fail;
            } else if (body[5] || body[4] < 1 || body[4] > 3 || ((body[4] == 1) != (next == 0))) goto fail;
        }
    } else if (type == W_DIAL_STATE) {
        if (!wire_outgoing_sid(sid) || len!=6 || !dial_state(body)) goto fail;
    } else if ((type != W_PING && (type < W_HFP || type > W_ERROR)) || (type == W_PING && (sid || len))) goto fail;
    uint8_t aad[16], enc[WIRE_BODY + TAG];
    char text[B64(WIRE_BODY + TAG) + 1];
    header(aad, type, sid, (uint32_t)w->tcp_tx);
    if (!gcm(w->keys[TCP_OUT], true, aad, sizeof aad, body ? body : aad, len, enc) ||
        !b64(enc, len+TAG, text, sizeof text)) goto fail;
    size_t used = formatted(snprintf(out, cap, V1"%s\",\"sid\":\"%016" PRIx64
        "\",\"seq\":\"%08" PRIx32 "\",\"data\":\"%s\"}\n",
        names[type], sid, (uint32_t)w->tcp_tx, text), cap);
    if (used) { ++w->tcp_tx; return used; }
fail:
    wire_clear(w);
    return 0;
}

static bool hex(const char **p, size_t n, uint64_t *value)
{
    uint64_t x = 0;
    while (n--) {
        char c = **p;
        unsigned d;
        if (c >= '0' && c <= '9') d = c-'0';
        else if (c >= 'a' && c <= 'f') d = c-'a'+10;
        else return false;
        ++*p;
        x = (x << 4) | d;
    }
    *value = x;
    return true;
}

bool wire_read(wire_t *w, const char *line, wire_frame_t *f) { return wire_read_mode(w,line,f,true); }

bool wire_read_mode(wire_t *w, const char *line, wire_frame_t *f, bool ota)
{
    if (!w->ready) return false;
    uint8_t enc[WIRE_BODY+TAG], aad[16];
    uint64_t sid, seq;
    size_t len;
    const char *s = line;
    enum wire_type type;
    if (!prefix(&s, V1)) goto fail;
    for (type = W_ANSWER; type <= W_DIAL_CANCEL; ++type) {
        if (type == W_FW_INFO || type == W_FW_STATUS) continue;
        const char *p = s;
        if (prefix(&p, names[type]) && prefix(&p, "\",\"sid\":\"")) { s = p; break; }
    }
    if (type > W_DIAL_CANCEL || (!ota && (wire_firmware(type) || wire_reverse(type))) ||
        !hex(&s, 16, &sid) || sid > INT64_MAX ||
        !prefix(&s, "\",\"seq\":\"") || !hex(&s, 8, &seq) || seq != w->tcp_rx ||
        !prefix(&s, "\",\"data\":\"") || !unb64(&s, enc, sizeof enc, &len) ||
        len < TAG || strcmp(s, "}\n")) goto fail;
    len -= TAG;
    header(aad, type, sid, (uint32_t)seq);
    if (!gcm(w->keys[TCP_IN], false, aad, sizeof aad, enc, len, f->body)) goto fail;
    if (wire_firmware(type)) {
        if (sid || !ota_length(type, len)) goto fail;
    } else if (wire_reverse(type)) {
        if (!wire_outgoing_sid(sid) || (type==W_DIAL ? len<9 || len>16 : len!=0)) goto fail;
    } else if (((type==W_CHECK || type==W_ANSWER) && (sid & WIRE_OUT_SID)) ||
        ((sid & WIRE_OUT_SID) && !wire_outgoing_sid(sid)) ||
        (type == W_PING && (sid || len)) || (type != W_PING && !sid) ||
        (type == W_AUDIO_START && (len != 2)) ||
        (type == W_AUDIO_STOP && len != 0) ||
        ((type == W_CHECK || type == W_ANSWER || type == W_HANGUP) && len != 4)) goto fail;
    f->type = type; f->sid = sid; f->len = len;
    ++w->tcp_rx;
    return true;
fail:
    mbedtls_platform_zeroize(f, sizeof *f);
    wire_clear(w);
    return false;
}

size_t wire_audio_write(wire_t *w, const wire_audio_t *f, uint8_t out[WIRE_AUDIO_MAX])
{
    if (!w->ready) return 0;
    if (!f->sid || f->frames < 1 || f->frames > 2 || w->audio_tx >= UINT32_MAX ||
        (uint64_t)f->slot + f->frames > (uint64_t)UINT32_MAX + 1) goto fail;
    header(out, 0x80, f->sid, (uint32_t)w->audio_tx);
    out[2] = 2;
    wire_put(out+16, 4, f->slot);
    wire_put(out+20, 4, f->ack);
    size_t n = f->frames * WIRE_ULAW;
    if (gcm(w->keys[UDP_OUT], true, out, 24, f->ulaw, n, out+24)) {
        ++w->audio_tx;
        return n + WIRE_AUDIO_OVERHEAD;
    }
fail:
    wire_clear(w);
    return 0;
}

bool wire_audio_read(wire_t *w, const uint8_t *in, size_t len, wire_audio_t *f)
{
    if (!w->ready || (len != 200 && len != 360) || memcmp(in, "RB\x02\x80", 4) ||
        w->audio_rx >= UINT32_MAX || wire_get(in+12, 4) != w->audio_rx) goto fail;
    f->sid = wire_get(in+4, 8);
    f->slot = (uint32_t)wire_get(in+16, 4);
    f->ack = (uint32_t)wire_get(in+20, 4);
    f->frames = (len - WIRE_AUDIO_OVERHEAD) / WIRE_ULAW;
    if (!f->sid || (uint64_t)f->slot + f->frames > (uint64_t)UINT32_MAX + 1 ||
        !gcm(w->keys[UDP_IN], false, in, 24, in+24, len-WIRE_AUDIO_OVERHEAD, f->ulaw)) goto fail;
    ++w->audio_rx;
    return true;
fail:
    mbedtls_platform_zeroize(f, sizeof *f);
    wire_clear(w);
    return false;
}
