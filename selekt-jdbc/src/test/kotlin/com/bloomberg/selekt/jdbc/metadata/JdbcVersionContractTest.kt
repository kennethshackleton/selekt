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

package com.bloomberg.selekt.jdbc.metadata

import com.bloomberg.selekt.SelektVersion
import com.bloomberg.selekt.jdbc.driver.SelektDriver
import java.util.Properties
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

// The regular test and testJava25 tasks execute this contract through JNI and FFM respectively.
internal class JdbcVersionContractTest {
    @Test
    fun metadataDescribesTheLoadedEngineAndSelektDriver() {
        val driver = SelektDriver()
        assertNotNull(driver.connect("jdbc:sqlite::memory:", Properties())).use { connection ->
            val engineVersion = connection.createStatement().use { statement ->
                statement.executeQuery("SELECT sqlite_version()").use { rows ->
                    assertTrue(rows.next())
                    rows.getString(1)
                }
            }
            val parts = engineVersion.split('.')
            connection.metaData.run {
                assertEquals(engineVersion, databaseProductVersion)
                assertEquals(parts[0].toInt(), databaseMajorVersion)
                assertEquals(parts[1].toInt(), databaseMinorVersion)
                assertEquals(SelektVersion.version, driverVersion)
                assertEquals(SelektDriver.DRIVER_VERSION, driverVersion)
                assertEquals(driver.majorVersion, driverMajorVersion)
                assertEquals(driver.minorVersion, driverMinorVersion)
                assertEquals(SelektDriver.MAJOR_VERSION, driverMajorVersion)
                assertEquals(SelektDriver.MINOR_VERSION, driverMinorVersion)
                assertEquals(4, jdbcMajorVersion)
                assertEquals(3, jdbcMinorVersion)
            }
        }
    }
}
