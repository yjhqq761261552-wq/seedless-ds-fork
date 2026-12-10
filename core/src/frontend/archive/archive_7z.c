#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "7z.h"
#include "7zAlloc.h"
#include "7zCrc.h"
#include "7zFile.h"
#include "Lzma2Dec.h"
#include "progress.h"

enum {
    BLOCK_BYTES = 64 * 1024,
    METHOD_COPY = 0,
    METHOD_LZMA = 0x30101,
    METHOD_LZMA2 = 0x21,
};

typedef struct {
    CFileInStream file;
    CLookToRead stream;
    CSzArEx db;
    ISzAlloc alloc;
    ISzAlloc temp;
} seven_zip_t;

typedef struct {
    FILE *file;
    Byte *memory;
    uint64_t skip;
    uint32_t size;
    uint32_t written;
    uint32_t crc;
    int extracting;
} seven_zip_output_t;

extern FILE *recon_archive_fopen(const char *path, const char *mode);

static pthread_once_t crc_once = PTHREAD_ONCE_INIT;

static int seven_zip_open(seven_zip_t *archive, const char *path)
{
    if (InFile_Open(&archive->file.file, path) != 0)
        return -1;
    archive->alloc = (ISzAlloc){ SzAlloc, SzFree };
    archive->temp = (ISzAlloc){ SzAllocTemp, SzFreeTemp };
    FileInStream_CreateVTable(&archive->file);
    LookToRead_CreateVTable(&archive->stream, 0);
    archive->stream.realStream = &archive->file.s;
    LookToRead_Init(&archive->stream);
    pthread_once(&crc_once, CrcGenerateTable);
    SzArEx_Init(&archive->db);
    if (SzArEx_Open(&archive->db, &archive->stream.s, &archive->alloc, &archive->temp) != SZ_OK) {
        File_Close(&archive->file.file);
        return -1;
    }
    return 0;
}

static void seven_zip_close(seven_zip_t *archive)
{
    SzArEx_Free(&archive->db, &archive->alloc);
    File_Close(&archive->file.file);
}

static int has_extension(const UInt16 *name, size_t length, const char *extension)
{
    const size_t suffix_length = strlen(extension);
    if (length <= suffix_length + 1 || name[length - suffix_length - 2] != '.')
        return 0;
    const UInt16 *suffix = name + length - suffix_length - 1;
    for (size_t i = 0; i < suffix_length; ++i) {
        unsigned actual = suffix[i];
        if (actual >= 'A' && actual <= 'Z')
            actual += 'a' - 'A';
        if (actual != (unsigned char)extension[i])
            return 0;
    }
    return 1;
}

static UInt32 seven_zip_find(const CSzArEx *db, const char *extension)
{
    if (!db->FileNameOffsets)
        return UINT32_MAX;
    UInt32 index;
    UInt16 *name = NULL;
    size_t capacity = 0;
    for (index = 0; index < db->db.NumFiles; ++index) {
        const CSzFileItem *entry = &db->db.Files[index];
        if (entry->IsDir || entry->IsAnti || !entry->HasStream || !entry->Size)
            continue;
        size_t length = SzArEx_GetFileNameUtf16(db, index, NULL);
        if (length > capacity) {
            UInt16 *larger = length <= SIZE_MAX / sizeof(*name)
                ? realloc(name, length * sizeof(*name)) : NULL;
            if (!larger)
                break;
            name = larger;
            capacity = length;
        }
        if (length == 0)
            continue;
        SzArEx_GetFileNameUtf16(db, index, name);
        if (has_extension(name, length, extension)) {
            free(name);
            return index;
        }
    }
    free(name);
    return UINT32_MAX;
}

static int seven_zip_write(seven_zip_output_t *output, const Byte *data, size_t size)
{
    const size_t skipped = output->skip < size ? (size_t)output->skip : size;
    output->skip -= skipped;
    data += skipped;
    size -= skipped;
    const uint32_t remaining = output->size - output->written;
    if (size > remaining)
        size = remaining;
    if (size) {
        if (output->file) {
            if (fwrite(data, 1, size, output->file) != size)
                return -1;
        } else {
            memcpy(output->memory + output->written, data, size);
        }
        output->written += (uint32_t)size;
        if (output->extracting)
            output->crc = CrcUpdate(output->crc, data, size);
    }
    if (output->extracting)
        ARCHIVE_PROGRESS->done += skipped + size;
    return 0;
}

static int seven_zip_copy(ILookInStream *stream, seven_zip_output_t *output, Byte *block)
{
    while (output->written < output->size) {
        size_t count = output->size - output->written;
        if (count > BLOCK_BYTES)
            count = BLOCK_BYTES;
        if (LookInStream_Read(stream, block, count) != SZ_OK ||
            seven_zip_write(output, block, count) != 0)
            return -1;
    }
    return 0;
}

static int seven_zip_decode(seven_zip_t *archive, const CSzCoderInfo *coder,
                           uint64_t packed, uint64_t unpacked,
                           seven_zip_output_t *output, Byte *blocks)
{
    CLzma2Dec decoder;
    Lzma2Dec_Construct(&decoder);
    const int lzma = coder->MethodID == METHOD_LZMA;
    SRes status;
    if (lzma) {
        if (coder->Props.size != LZMA_PROPS_SIZE)
            return -1;
        status = LzmaDec_Allocate(&decoder.decoder, coder->Props.data, LZMA_PROPS_SIZE, &archive->alloc);
        if (status == SZ_OK)
            LzmaDec_Init(&decoder.decoder);
    } else {
        if (coder->Props.size != 1)
            return -1;
        status = Lzma2Dec_Allocate(&decoder, coder->Props.data[0], &archive->alloc);
        if (status == SZ_OK)
            Lzma2Dec_Init(&decoder);
    }

    Byte *decoded = blocks + BLOCK_BYTES;
    size_t cursor = 0, available = 0;
    uint64_t until_output_end = output->skip + output->size;
    const int finish_folder = until_output_end == unpacked;
    int result = -1;
    while (status == SZ_OK) {
        if (cursor == available && packed != 0) {
            available = packed < BLOCK_BYTES ? (size_t)packed : BLOCK_BYTES;
            if (LookInStream_Read(&archive->stream.s, blocks, available) != SZ_OK)
                break;
            packed -= available;
            cursor = 0;
        }
        SizeT in_size = available - cursor;
        SizeT out_size = until_output_end < BLOCK_BYTES ? (SizeT)until_output_end : BLOCK_BYTES;
        ELzmaFinishMode finish = finish_folder && out_size == until_output_end
            ? LZMA_FINISH_END : LZMA_FINISH_ANY;
        ELzmaStatus decoded_status;
        if (lzma) {
            status = LzmaDec_DecodeToBuf(&decoder.decoder, decoded, &out_size,
                                         blocks + cursor, &in_size, finish, &decoded_status);
        } else {
            status = Lzma2Dec_DecodeToBuf(&decoder, decoded, &out_size,
                                          blocks + cursor, &in_size, finish, &decoded_status);
        }
        if (status != SZ_OK || seven_zip_write(output, decoded, out_size) != 0)
            break;
        cursor += in_size;
        until_output_end -= out_size;
        if (until_output_end == 0 &&
            (!finish_folder || decoded_status == LZMA_STATUS_FINISHED_WITH_MARK ||
             (lzma && decoded_status == LZMA_STATUS_MAYBE_FINISHED_WITHOUT_MARK))) {
            result = 0;
            break;
        }
        if ((in_size == 0 && out_size == 0) || decoded_status == LZMA_STATUS_FINISHED_WITH_MARK)
            break;
    }
    Lzma2Dec_Free(&decoder, &archive->alloc);
    return result;
}

static int seven_zip_read(seven_zip_t *archive, UInt32 index, uint32_t offset,
                          seven_zip_output_t *output)
{
    const CSzArEx *db = &archive->db;
    const UInt32 folder_index = db->FileIndexToFolderIndexMap[index];
    if (folder_index >= db->db.NumFolders)
        return -1;
    CSzFolder *folder = &db->db.Folders[folder_index];
    const UInt32 first = db->FolderStartFileIndex[folder_index];
    const UInt32 pack_index = db->FolderStartPackStreamIndex[folder_index];
    if (first > index || pack_index >= db->db.NumPackStreams ||
        folder->NumCoders != 1 || folder->NumPackStreams != 1)
        return -1;
    const CSzCoderInfo *coder = &folder->Coders[0];
    const UInt64 method = coder->MethodID;
    if (method != METHOD_COPY && method != METHOD_LZMA && method != METHOD_LZMA2)
        return -1;

    const uint64_t unpacked = SzFolder_GetUnpackSize(folder);
    uint64_t start = offset;
    for (UInt32 i = first; i < index; ++i) {
        if (start > unpacked || db->db.Files[i].Size > unpacked - start)
            return -1;
        start += db->db.Files[i].Size;
    }
    if (start > unpacked || output->size > unpacked - start)
        return -1;
    const uint64_t packed = db->db.PackSizes[pack_index];
    uint64_t stream_pos = SzArEx_GetFolderStreamPos(db, folder_index, 0);
    if (method == METHOD_COPY) {
        if (unpacked != packed || start > UINT64_MAX - stream_pos)
            return -1;
        stream_pos += start;
        start = 0;
    }
    if (stream_pos > INT64_MAX || LookInStream_SeekTo(&archive->stream.s, stream_pos) != SZ_OK)
        return -1;

    output->skip = start;
    if (output->extracting) {
        ARCHIVE_PROGRESS->done = 0;
        ARCHIVE_PROGRESS->total = start + output->size;
    }
    Byte *blocks = malloc(method == METHOD_COPY ? BLOCK_BYTES : 2 * BLOCK_BYTES);
    if (!blocks)
        return -1;
    const int result = method == METHOD_COPY
        ? seven_zip_copy(&archive->stream.s, output, blocks)
        : seven_zip_decode(archive, coder, packed, unpacked, output, blocks);
    free(blocks);
    return result;
}

int archive_7z_read_range(const char *path, const char *extension, uint32_t *found_size,
                          void *dest, uint32_t size, int32_t offset)
{
    *found_size = 0;
    seven_zip_t archive;
    if (seven_zip_open(&archive, path) != 0)
        return -1;

    int result = -1;
    const UInt32 index = seven_zip_find(&archive.db, extension);
    if (index != UINT32_MAX) {
        const uint64_t entry_size = archive.db.db.Files[index].Size;
        if (entry_size <= UINT32_MAX) {
            *found_size = (uint32_t)entry_size;
            if (!dest || size == 0) {
                result = 0;
            } else if (offset >= 0 && (uint64_t)offset + size <= entry_size) {
                seven_zip_output_t output = { .memory = dest, .size = size };
                result = seven_zip_read(&archive, index, (uint32_t)offset, &output);
            }
        }
    }
    seven_zip_close(&archive);
    return result;
}

void *archive_7z_extract_by_extension(const char *path, const char *extension,
                                      uint32_t *output_size, const char *dest)
{
    *output_size = 0;
    seven_zip_t archive;
    if (seven_zip_open(&archive, path) != 0)
        return NULL;

    const UInt32 index = seven_zip_find(&archive.db, extension);
    void *result = NULL;
    if (index != UINT32_MAX) {
        const CSzFileItem *entry = &archive.db.db.Files[index];
        if (entry->Size <= UINT32_MAX) {
            seven_zip_output_t output = {
                .size = (uint32_t)entry->Size, .crc = CRC_INIT_VAL, .extracting = 1,
            };
            if (dest)
                output.file = recon_archive_fopen(dest, "wb");
            else
                output.memory = malloc(output.size);
            if (output.file || output.memory) {
                int ok = seven_zip_read(&archive, index, 0, &output) == 0 &&
                    output.written == output.size &&
                    (!entry->CrcDefined || CRC_GET_DIGEST(output.crc) == entry->Crc);
                if (output.file && fclose(output.file) != 0)
                    ok = 0;
                if (ok) {
                    *output_size = output.size;
                    result = dest ? (void *)(uintptr_t)1 : output.memory;
                } else {
                    free(output.memory);
                }
            }
        }
    }
    seven_zip_close(&archive);
    return result;
}
