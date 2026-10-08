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

package com.bloomberg.selekt.cluster

import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Issues a throwaway cluster CA and per-node mTLS certificates with the JDK's keytool, written as PEM files. */
internal class TestCertificateAuthority(private val directory: Path, private val clusterId: String) {
    private val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
    private val caStore = directory.resolve("ca.p12")
    private val caCertificate = directory.resolve("ca.crt")

    init {
        Files.createDirectories(directory)
        keytool(
            "-genkeypair", "-alias", "ca", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=selekt-test-ca",
            "-ext", "bc:c", "-validity", "2", "-keystore", caStore.toString(), "-storetype", "PKCS12",
            "-storepass", PASSWORD
        )
        Files.writeString(
            caCertificate,
            keytool(
                "-exportcert", "-alias", "ca", "-rfc", "-keystore", caStore.toString(), "-storepass", PASSWORD
            )
        )
    }

    /** Issues a cluster-identity URI plus shared loopback names used only for TLS endpoint verification. */
    fun issue(nodeId: String): SelektClusterTlsConfiguration {
        val store = directory.resolve("$nodeId.p12")
        val request = directory.resolve("$nodeId.csr")
        val leaf = directory.resolve("$nodeId-leaf.crt")
        keytool(
            "-genkeypair", "-alias", nodeId, "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=$nodeId",
            "-validity", "2", "-keystore", store.toString(), "-storetype", "PKCS12", "-storepass", PASSWORD
        )
        keytool(
            "-certreq", "-alias", nodeId, "-keystore", store.toString(), "-storepass", PASSWORD,
            "-file", request.toString()
        )
        keytool(
            "-gencert", "-alias", "ca", "-keystore", caStore.toString(), "-storepass", PASSWORD, "-rfc",
            "-infile", request.toString(), "-outfile", leaf.toString(), "-validity", "2",
            "-ext", "SAN=uri:selekt-cluster://$clusterId/$nodeId,dns:localhost,ip:127.0.0.1",
            "-ext", "KU=digitalSignature,keyEncipherment",
            "-ext", "EKU=serverAuth,clientAuth"
        )
        val chain = directory.resolve("$nodeId-chain.crt")
        Files.writeString(chain, Files.readString(leaf) + Files.readString(caCertificate))
        val key = KeyStore.getInstance("PKCS12").run {
            Files.newInputStream(store).use { load(it, PASSWORD.toCharArray()) }
            getKey(nodeId, PASSWORD.toCharArray())
        }
        val privateKey = directory.resolve("$nodeId-key.key")
        Files.writeString(
            privateKey,
            "-----BEGIN PRIVATE KEY-----\n" +
                Base64.getMimeEncoder(PEM_LINE_LENGTH, "\n".toByteArray()).encodeToString(key.encoded) +
                "\n-----END PRIVATE KEY-----\n"
        )
        return SelektClusterTlsConfiguration(
            privateKey = privateKey.toAbsolutePath(),
            certificateChain = chain.toAbsolutePath(),
            trustStore = caCertificate.toAbsolutePath()
        )
    }

    private fun keytool(vararg arguments: String): String {
        val process = ProcessBuilder(keytool, *arguments).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(KEYTOOL_TIMEOUT_SECONDS, TimeUnit.SECONDS) && process.exitValue() == 0) {
            "keytool ${arguments.first()} failed: $output"
        }
        return output
    }

    private companion object {
        const val PASSWORD = "selekt-test"
        const val PEM_LINE_LENGTH = 64
        const val KEYTOOL_TIMEOUT_SECONDS = 60L
    }
}
