package com.kangle.kardleaf.data.repository

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

internal enum class FolderProtection(val prefix: String) {
    Hidden(FolderLock.HIDDEN),
    Encrypted(FolderLock.ENCRYPTED),
}

internal object FolderLock {
    const val HIDDEN = ".hidden-"
    const val ENCRYPTED = ".encrypted-"
    const val SYSTEM_FOLDER = ".KardLeaf"
    const val PRIVATE_FOLDER = "$SYSTEM_FOLDER/encrypted"
    const val TIMEOUT_MS = 60_000L

    // Shared by Room's UI queries. File indexing and repair must still see every row.
    // Ordinary paths without dots cannot contain the lock prefix. Avoid normalizing them on each query.
    const val PUBLIC_FOLDER_SQL =
        "(instr(folder, '.') = 0 OR (instr('/' || lower(folder), '/$HIDDEN') = 0 AND " +
            "instr('/' || lower(folder), '/$ENCRYPTED') = 0 AND " +
            "instr('/' || lower(folder) || '/', lower('/$PRIVATE_FOLDER/')) = 0))"
    const val VISIBLE_SQL = "(:includePrivate OR $PUBLIC_FOLDER_SQL)"

    const val VISIBLE_RECORD_SQL = "(:includePrivate OR noteId IN (" +
        "SELECT recordId FROM notes WHERE $PUBLIC_FOLDER_SQL UNION ALL SELECT filePath FROM notes WHERE $PUBLIC_FOLDER_SQL))"

    private fun marker(name: String) = FolderProtection.entries.firstOrNull { name.startsWith(it.prefix, true) }

    fun isMarker(name: String) = marker(name) != null

    fun inPrivateFolder(path: String): Boolean =
        path.startsWith(PRIVATE_FOLDER, ignoreCase = true) &&
            (path.length == PRIVATE_FOLDER.length || path[PRIVATE_FOLDER.length] == '/')

    fun isPrivateSubfolder(folder: String) = inPrivateFolder(folder) && !folder.equals(PRIVATE_FOLDER, true)

    fun protection(path: String): FolderProtection? {
        if ('.' !in path) return null
        // Sync and backup paths can include the configured trash directory.
        if (path.contains(SYSTEM_FOLDER, true)) {
            val normalized = "/" + path.replace('\\', '/') + "/"
            if (normalized.contains("/$PRIVATE_FOLDER/", true)) return FolderProtection.Encrypted
        }
        if (!path.contains(HIDDEN, true) && !path.contains(ENCRYPTED, true)) return null
        return path.split('/', '\\').firstNotNullOfOrNull { marker(it.trim()) }
    }

    fun encrypted(path: String) = protection(path) == FolderProtection.Encrypted

    fun independentlyEncrypted(path: String) = path.isJenc() && !encrypted(parent(path))

    fun encryptionRoot(folder: String): String? {
        if (inPrivateFolder(folder)) return PRIVATE_FOLDER
        if (!folder.contains(ENCRYPTED, true) || !encrypted(folder)) return null
        val start = ("/$folder").indexOf("/$ENCRYPTED", ignoreCase = true)
        return if (start < 0) null else folder.substring(0, folder.indexOf('/', start).takeIf { it >= 0 } ?: folder.length)
    }

    fun targetName(folder: String, name: String) =
        if (!name.isJenc() && encrypted(folder)) "$name.jenc" else name

    fun renamedLeaf(path: String, name: String) = marker(path.substringAfterLast('/'))?.prefix.orEmpty() + name

    fun contains(path: String) = protection(path) != null

    fun isRoot(path: String): Boolean =
        isMarker(path.substringAfterLast('/')) && !contains(parent(path))

    fun parent(path: String): String = path.substringBeforeLast('/', "")

    fun displayName(path: String): String {
        if (path.equals(PRIVATE_FOLDER, true)) return "隐私"
        val name = path.substringAfterLast('/')
        return marker(name)?.let { name.drop(it.prefix.length).ifBlank { name } } ?: name
    }

    fun displayPath(path: String): String =
        if (inPrivateFolder(path)) "隐私" + path.drop(PRIVATE_FOLDER.length)
        else if (!contains(path)) path else path.split('/').joinToString("/", transform = ::displayName)

    fun destination(path: String, trash: String = ".trash", strategy: FolderProtection = FolderProtection.Hidden): String? {
        val parts = path.split('/')
        if (parts.any { it.isBlank() || it == ".." || it == "." || it != it.trim() || '\\' in it }) return null
        if (contains(trash)) return null
        val name = parts.last()
        if (isRoot(path)) {
            val original = displayName(name)
            if (original.startsWith('.') || original == "Archived" || original == "Trash" || original == trash) return null
            return path.dropLast(name.length) + original
        }
        if (parts.any { it.startsWith('.') || it == "Archived" || it == "Trash" || it == trash }) return null
        return path.dropLast(name.length) + strategy.prefix + name
    }

    fun canCreateLabel(path: String) =
        !inPrivateFolder(path) && !isMarker(path.substringAfterLast('/'))

    fun canRelocate(from: String, to: String): Boolean {
        if (inPrivateFolder(from) || inPrivateFolder(to)) return false
        if (isRoot(from)) {
            return parent(from) == parent(to) && isRoot(to) && protection(from) == protection(to) &&
                destination(to) != null
        }
        if (isMarker(to.substringAfterLast('/'))) return false
        return !contains(from) || protection(from) == protection(to)
    }

    fun archivePath(folder: String) = if (contains(folder)) "$folder/Archived" else ".KardLeaf/Archive"

    // Local archives already have a physical parent. Only an unmatched row can own a global archive.
    fun globalArchiveFolder(candidates: List<String>?, hasLocalArchive: (String) -> Boolean): String =
        candidates?.singleOrNull { !hasLocalArchive(it) }.orEmpty()

    fun canAccess(path: String, unlocked: Boolean) = unlocked || !contains(path)

    fun expired(start: Long, now: Long) = now - start >= TIMEOUT_MS
}

/** Device-local verifier, independent of the launch password. Never store the PIN. */
internal object FolderPin {
    private const val ITERATIONS = 160_000

    fun create(pin: String): String {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        return (salt + derive(pin, salt)).joinToString("") { "%02x".format(it) }
    }

    fun matches(pin: String, stored: String): Boolean {
        if (stored.length != 72) return false
        val bytes = stored.chunked(2).map { it.toIntOrNull(16)?.toByte() ?: return false }.toByteArray()
        return MessageDigest.isEqual(bytes.copyOfRange(16, 36), derive(pin, bytes.copyOf(16)))
    }

    private fun derive(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, ITERATIONS, 160)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
