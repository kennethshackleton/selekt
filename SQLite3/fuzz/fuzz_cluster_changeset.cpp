/*
 * Copyright 2026 Bloomberg Finance L.P.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#include "fuzz_support.h"

#include <vector>

extern "C" int selekt_changeset_validate(int size, void* changeset);
extern "C" int selekt_changeset_apply_strict(sqlite3* db, int size, const void* changeset);

namespace {

std::vector<uint8_t> capturedInsert(const uint8_t* data, std::size_t size) {
    selekt::fuzz::Database source;
    if (source.get() == nullptr || sqlite3_exec(
            source.get(), "CREATE TABLE fuzz_items(id INTEGER PRIMARY KEY, value BLOB)", nullptr, nullptr, nullptr
        ) != SQLITE_OK) return {};
    sqlite3_session* session = nullptr;
    if (sqlite3session_create(source.get(), "main", &session) != SQLITE_OK) return {};
    std::vector<uint8_t> result;
    if (sqlite3session_attach(session, "fuzz_items") == SQLITE_OK) {
        sqlite3_stmt* statement = nullptr;
        if (sqlite3_prepare_v2(
                source.get(), "INSERT INTO fuzz_items VALUES(1, ?)", -1, &statement, nullptr
            ) == SQLITE_OK) {
            sqlite3_bind_blob64(statement, 1, data, size, SQLITE_STATIC);
            sqlite3_step(statement);
        }
        sqlite3_finalize(statement);
        int changesetSize = 0;
        void* changeset = nullptr;
        if (sqlite3session_changeset(session, &changesetSize, &changeset) == SQLITE_OK && changesetSize > 0) {
            const auto* bytes = static_cast<const uint8_t*>(changeset);
            result.assign(bytes, bytes + changesetSize);
        }
        sqlite3_free(changeset);
    }
    sqlite3session_delete(session);
    return result;
}

std::vector<uint8_t> candidate(const uint8_t* data, std::size_t size) {
    if (size == 0 || (data[0] & 1U) == 0) return {data, data + size};
    auto result = capturedInsert(data + 1, size - 1);
    if ((data[0] & 2U) != 0 && !result.empty()) {
        for (std::size_t offset = 1; offset < size; ++offset) {
            const std::size_t index = data[offset] % result.size();
            result[index] ^= data[(offset + 1) % size];
        }
    }
    return result;
}

}

extern "C" int LLVMFuzzerTestOneInput(const uint8_t* data, std::size_t size) {
    if (size > selekt::fuzz::MAX_INPUT_SIZE) return 0;
    static constexpr uint8_t EMPTY = 0;
    if (data == nullptr) data = &EMPTY;
    auto changeset = candidate(data, size);
    void* bytes = changeset.empty() ? nullptr : changeset.data();
    const int validation = selekt_changeset_validate(static_cast<int>(changeset.size()), bytes);

    selekt::fuzz::Database target;
    if (target.get() == nullptr) return 0;
    sqlite3_exec(target.get(), "CREATE TABLE fuzz_items(id INTEGER PRIMARY KEY, value BLOB)", nullptr, nullptr, nullptr);
    if (validation == SQLITE_OK) {
        selekt_changeset_apply_strict(target.get(), static_cast<int>(changeset.size()), bytes);
    }
    selekt::fuzz::executeSql(target.get(), "PRAGMA integrity_check; SELECT * FROM fuzz_items");
    return 0;
}
