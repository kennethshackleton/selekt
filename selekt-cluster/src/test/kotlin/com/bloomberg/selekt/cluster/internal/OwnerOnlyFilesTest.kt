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

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir

internal class OwnerOnlyFilesTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    fun `created directories and files are restricted while existing parents are untouched`() {
        assumeTrue(temporaryDirectory.fileSystem.supportedFileAttributeViews().contains("posix"))
        val shared = temporaryDirectory.resolve("shared").also { Files.createDirectory(it) }
        Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwxr-xr-x"))

        val nested = shared.resolve("a/b")
        createOwnerOnlyDirectories(nested)
        val file = nested.resolve("data.db")
        restrictFileToOwner(file)

        assertEquals("rwxr-xr-x", permissions(shared))
        assertEquals("rwx------", permissions(shared.resolve("a")))
        assertEquals("rwx------", permissions(nested))
        assertEquals("rw-------", permissions(file))
    }

    @Test
    fun `existing dedicated directories and files are tightened`() {
        assumeTrue(temporaryDirectory.fileSystem.supportedFileAttributeViews().contains("posix"))
        val directory = temporaryDirectory.resolve("raft").also { Files.createDirectory(it) }
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"))
        val file = temporaryDirectory.resolve("replica.db").also { Files.createFile(it) }
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"))

        restrictDirectoryToOwner(directory)
        restrictFileToOwner(file)

        assertEquals("rwx------", permissions(directory))
        assertEquals("rw-------", permissions(file))
    }

    private fun permissions(path: Path) = PosixFilePermissions.toString(Files.getPosixFilePermissions(path))
}
