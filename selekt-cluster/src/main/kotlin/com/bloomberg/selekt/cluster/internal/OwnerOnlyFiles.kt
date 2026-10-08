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

package com.bloomberg.selekt.cluster.internal

import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

// Replicated data is not yet encrypted at rest, so it must at least not be readable by other local accounts.
private val OWNER_ONLY_DIRECTORY = PosixFilePermissions.fromString("rwx------")
private val OWNER_ONLY_FILE = PosixFilePermissions.fromString("rw-------")

private fun Path.supportsPosixPermissions() =
    fileSystem.supportedFileAttributeViews().contains("posix")

/** Creates any missing directories of [directory] readable only by the owner; existing ones are left unchanged. */
internal fun createOwnerOnlyDirectories(directory: Path) {
    if (directory.supportsPosixPermissions()) {
        Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(OWNER_ONLY_DIRECTORY))
    } else {
        Files.createDirectories(directory)
    }
}

/** Restricts a directory dedicated to the cluster, creating it if necessary, to its owner. */
internal fun restrictDirectoryToOwner(directory: Path) {
    createOwnerOnlyDirectories(directory)
    if (directory.supportsPosixPermissions()) {
        Files.setPosixFilePermissions(directory, OWNER_ONLY_DIRECTORY)
    }
}

/**
 * Creates [file] readable only by its owner, or restricts it if it exists. SQLite gives a database's journal, WAL and
 * shared-memory files the database file's permissions.
 */
internal fun restrictFileToOwner(file: Path) {
    if (!file.supportsPosixPermissions()) {
        return
    }
    try {
        Files.createFile(file, PosixFilePermissions.asFileAttribute(OWNER_ONLY_FILE))
    } catch (_: FileAlreadyExistsException) {
        Files.setPosixFilePermissions(file, OWNER_ONLY_FILE)
    }
}
