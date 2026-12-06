package com.ailamp.app

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateOptions
import java.util.EnumSet
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import com.rapid7.client.dcerpc.mssrvs.ServerService
import com.rapid7.client.dcerpc.transport.SMBTransportFactories
import java.util.concurrent.TimeUnit

/** Verify that a saved SMB profile can open its configured directory. */
class SmbConnectionCheck {
    fun listShares(
        host: String, port: Int, domain: String, username: String, password: String, anonymous: Boolean,
    ): List<String> = withSession(host, port, domain, username, password, anonymous) { session ->
        val transport = SMBTransportFactories.SRVSVC.getTransport(session)
        ServerService(transport).shares1.asSequence()
            .filter { it.type == 0 } // Public disk shares. Printers, IPC and administrative shares are excluded.
            .map { it.netName }
            .filter { it.isNotBlank() && !it.endsWith('$') && it.none { char -> char in "/\\\u0000" } }
            .distinct()
            .sortedBy { it.lowercase() }
            .toList()
    }

    internal fun <T> withSession(
        host: String, port: Int, domain: String, username: String, password: String, anonymous: Boolean,
        action: (com.hierynomus.smbj.session.Session) -> T,
    ): T {
        val config = SmbConfig.builder()
            .withSigningRequired(!anonymous)
            .withDfsEnabled(false)
            .withTimeout(5, TimeUnit.SECONDS)
            .withSoTimeout(5, TimeUnit.SECONDS)
            .apply {
                // SMBJ's SMB3 key derivation requires a session key; anonymous login has none.
                if (anonymous) withDialects(SMB2Dialect.SMB_2_1, SMB2Dialect.SMB_2_0_2)
            }
            .build()
        return SMBClient(config).use { client ->
            client.connect(host, port).use { connection ->
                val chars = password.toCharArray()
                try {
                    val auth = if (anonymous) AuthenticationContext.anonymous()
                        else AuthenticationContext(username, chars, domain.takeIf(String::isNotBlank))
                    connection.authenticate(auth).use(action)
                } finally {
                    chars.fill('\u0000')
                }
            }
        }
    }

    fun test(
        host: String, port: Int, shareName: String, directory: String, domain: String,
        username: String, password: String, anonymous: Boolean,
    ): String {
        return try {
            withSession(host, port, domain, username, password, anonymous) { session ->
                session.connectShare(shareName).use { share ->
                    if (share !is DiskShare) false
                    else {
                        share.openDirectory(
                            directory.replace('/', '\\'),
                            setOf(AccessMask.FILE_LIST_DIRECTORY),
                            EnumSet.noneOf(FileAttributes::class.java),
                            SMB2ShareAccess.ALL,
                            SMB2CreateDisposition.FILE_OPEN,
                            EnumSet.of(SMB2CreateOptions.FILE_DIRECTORY_FILE),
                        ).use { }
                        true
                    }
                }
            }.let { if (it) "ok" else "smb_share" }
        } catch (error: SMBApiException) {
            when (error.status) {
                NtStatus.STATUS_LOGON_FAILURE, NtStatus.STATUS_ACCOUNT_DISABLED -> "auth"
                NtStatus.STATUS_BAD_NETWORK_NAME, NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
                NtStatus.STATUS_OBJECT_PATH_NOT_FOUND, NtStatus.STATUS_ACCESS_DENIED -> "smb_share"
                else -> "connection"
            }
        } catch (_: Exception) {
            "connection"
        }
    }
}
