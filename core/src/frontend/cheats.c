#include <stdint.h>
#include <string.h>
#include <stdlib.h>
#include "frontend/cheats/cheats.h"
#include "hires_runtime.h"
#include "blob_symbols.h"
#include <stddef.h>
#include "mem_access.h"


static void (*core_free)(void *);

static void release(void *p)
{
    if (!core_free) core_free = (void (*)(void *))sym_libc_free;
    core_free(p);
}





void cheats_list_free_all(void *param_1)
{

    unsigned char *obj = (unsigned char *)param_1;

    unsigned char *descriptor = obj + 1040;

    uint32_t count = rd32(obj + 1056);

    if (count != 0) {
        uint64_t shift = 0;
        uint64_t i = 0;
        do {

            unsigned char *base = (unsigned char *)rd_ptr(obj + 1040);

            unsigned char *elem = base + shift;

            release(rd_ptr(elem + 8));
            release(rd_ptr(elem));

            count = rd32(obj + 1056);
            i += 1;
            shift += 0x28;

        } while (i < (uint64_t)count);
    }

    release(rd_ptr(obj + 1040));
    release(rd_ptr(obj + 1048));

    wr64(descriptor, 0);
    wr64(descriptor + 8, 0);

    wr32(descriptor + 16, 0);
}

uint32_t cheats_list_add_entry(unsigned char *context, const char *name,
                               const void *codes, uint32_t count)
{
    cheats_t *cheats = (cheats_t *)context;
    const uint32_t old_count = cheats->user_count;
    const size_t code_bytes = (size_t)count * sizeof(int32_t);
    const size_t name_bytes = strlen(name) + 1;
    if (count == 0 || (count & 1u) || old_count == UINT32_MAX)
        return 1;

    char *new_name = malloc(name_bytes);
    int32_t *new_codes = malloc(code_bytes);
    cheat_entry_t *entries = malloc(((size_t)old_count + 1) * sizeof(*entries));
    uint8_t *flags = malloc((size_t)old_count + 1);
    if (!new_name || !new_codes || !entries || !flags) {
        free(new_name);
        free(new_codes);
        free(entries);
        free(flags);
        return 1;
    }

    memcpy(new_name, name, name_bytes);
    memcpy(new_codes, codes, code_bytes);
    if (old_count != 0) {
        memcpy(entries, cheats->user_entries, old_count * sizeof(*entries));
        memcpy(flags, cheats->user_flags, old_count);
    }
    flags[old_count] = 0;
    entries[old_count] = (cheat_entry_t) {
        .codes = new_codes, .name = new_name, .code_words = count, .folder = CHEAT_FOLDER_NONE,
    };
    for (uint32_t i = 0; i <= old_count; ++i)
        entries[i].enabled = &flags[i];

    free(cheats->user_entries);
    free(cheats->user_flags);
    cheats->user_entries = entries;
    cheats->user_flags = flags;
    cheats->user_count = old_count + 1;
    return 0;
}
