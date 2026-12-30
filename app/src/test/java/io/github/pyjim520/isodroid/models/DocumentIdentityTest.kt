package io.github.pyjim520.isodroid.models

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T23 的文档同一性判断。
 *
 * 判错有两个方向都危险的后果：假阳性会「复制自己」或让恢复匹配到无关条目；
 * 假阴性会重复导入同一文件。所以这里对每个维度单独断言。
 */
class DocumentIdentityTest {

    private val auth = "com.android.externalstorage.documents"

    @Test
    fun matchesFileDirectlyInsideTheLibraryDirectory() {
        assertTrue(
            DocumentIdentity.isSameFile(
                auth, "primary:Download/PE/WinPE 2026.iso",
                auth, "primary:Download/PE", "WinPE 2026.iso"
            )
        )
    }

    @Test
    fun matchesFileDirectlyAtTheVolumeRoot() {
        // 卷根的树 id 以 ":" 结尾，不能再补 "/"。
        assertTrue(
            DocumentIdentity.isSameFile(
                auth, "primary:WinPE 2026.iso",
                auth, "primary:", "WinPE 2026.iso"
            )
        )
    }

    @Test
    fun matchesFileAtSdCardVolumeRoot() {
        assertTrue(
            DocumentIdentity.isSameFile(
                auth, "A1B2-3C4D:data.img",
                auth, "A1B2-3C4D:", "data.img"
            )
        )
    }

    @Test
    fun differentAuthorityIsNeverTheSameFile() {
        // 形状完全相同但来自另一个 provider —— 绝不能当成同一文件。
        assertFalse(
            DocumentIdentity.isSameFile(
                "com.google.android.apps.docs", "primary:Download/PE/x.iso",
                auth, "primary:Download/PE", "x.iso"
            )
        )
    }

    @Test
    fun differentDirectoryIsNotTheSameFile() {
        assertFalse(
            DocumentIdentity.isSameFile(
                auth, "primary:Download/Other/x.iso",
                auth, "primary:Download/PE", "x.iso"
            )
        )
    }

    @Test
    fun differentFileNameIsNotTheSameFile() {
        assertFalse(
            DocumentIdentity.isSameFile(
                auth, "primary:Download/PE/y.iso",
                auth, "primary:Download/PE", "x.iso"
            )
        )
    }

    @Test
    fun subdirectoryIsNotTheSameFile() {
        // 库内还有一层同名子目录时不能误判。
        assertFalse(
            DocumentIdentity.isSameFile(
                auth, "primary:Download/PE/sub/x.iso",
                auth, "primary:Download/PE", "x.iso"
            )
        )
    }

    @Test
    fun blankInputsAreNotTheSameFile() {
        assertFalse(DocumentIdentity.isSameFile(null, "a", auth, "primary:", "x.iso"))
        assertFalse(DocumentIdentity.isSameFile(auth, null, auth, "primary:", "x.iso"))
        assertFalse(DocumentIdentity.isSameFile(auth, "primary:x.iso", null, "primary:", "x.iso"))
        assertFalse(DocumentIdentity.isSameFile(auth, "primary:x.iso", auth, null, "x.iso"))
        assertFalse(DocumentIdentity.isSameFile(auth, "primary:x.iso", auth, "primary:", ""))
    }

    @Test
    fun unsafeFileNameIsRejected() {
        assertFalse(
            DocumentIdentity.isSameFile(
                auth, "primary:Download/PE/../evil.iso",
                auth, "primary:Download/PE", "../evil.iso"
            )
        )
        assertFalse(
            DocumentIdentity.isSameFile(
                auth, "primary:Download/PE/a/b.iso",
                auth, "primary:Download/PE", "a/b.iso"
            )
        )
    }
}
