package honnyaku

import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile

internal interface CommentRangeProvider {
    // Null delegates to the language's PSI.
    fun commentRanges(project: Project, file: VirtualFile, text: CharSequence): List<TextRange>?

    companion object {
        val EP_NAME = ExtensionPointName.create<CommentRangeProvider>("honnyaku.intellij-honnyaku.commentRangeProvider")
    }
}
