package io.github.pyjim520.isodroid.data

import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LibraryTreeFilesTest {
    @Test
    fun createUsesParentDocumentUriRatherThanBareTreeUri() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for (id in listOf("primary:", "primary:Download/镜像", "A1B2-3C4D:ISO")) {
            val tree = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", id)
            val parent = LibraryTreeFiles(context, tree.toString()).parentDocumentUri
            assertEquals(id, DocumentsContract.getDocumentId(parent))
            assertEquals(id, DocumentsContract.getTreeDocumentId(parent))
            assertEquals(tree.authority, parent.authority)
        }
    }
}
