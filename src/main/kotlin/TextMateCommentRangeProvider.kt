package honnyaku

import com.intellij.openapi.fileTypes.SyntaxHighlighterFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.plugins.textmate.TextMateFileType
import org.jetbrains.plugins.textmate.language.syntax.lexer.TextMateElementType
import org.jetbrains.plugins.textmate.language.syntax.lexer.TextMateScope

internal class TextMateCommentRangeProvider : CommentRangeProvider {
    override fun commentRanges(project: Project, file: VirtualFile, text: CharSequence): List<TextRange>? {
        if (file.fileType != TextMateFileType.INSTANCE) return null
        val lexer = SyntaxHighlighterFactory.getSyntaxHighlighter(file.fileType, project, file)?.highlightingLexer ?: return emptyList()
        lexer.start(text)
        val ranges = mutableListOf<TextRange>()
        var previousScope: TextMateScope? = null
        while (lexer.tokenType != null) {
            val scope = generateSequence((lexer.tokenType as? TextMateElementType)?.scope) { it.parent }
                .lastOrNull { it.scopeName == "comment" || it.scopeName?.startsWith("comment.") == true }
            if (scope != null) {
                val previous = ranges.lastOrNull()
                if (scope == previousScope && previous?.endOffset == lexer.tokenStart) {
                    ranges[ranges.lastIndex] = TextRange(previous.startOffset, lexer.tokenEnd)
                } else {
                    ranges.add(TextRange(lexer.tokenStart, lexer.tokenEnd))
                }
            }
            previousScope = scope
            lexer.advance()
        }
        return ranges.filterNot { it.isEmpty || it.subSequence(text).isBlank() }
    }
}
