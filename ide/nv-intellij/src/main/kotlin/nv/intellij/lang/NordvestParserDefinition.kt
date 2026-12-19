package nv.intellij.lang

import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.lang.ASTNode
import com.intellij.lang.ParserDefinition
import com.intellij.lang.PsiParser
import com.intellij.lexer.Lexer
import com.intellij.openapi.project.Project
import com.intellij.psi.FileViewProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet
import nv.intellij.lexer.NordvestLexer
import nv.intellij.lexer.NordvestTokenTypes

/**
 * A Nordvest file is, to IntelliJ, its tokens in a row. The structure of a program is the
 * compiler's to know: the structure view, navigation and the rest ask it (package `analysis`)
 * and do not read a tree built here.
 */
class NordvestParserDefinition : ParserDefinition {

    companion object {
        @JvmField
        val FILE = IFileElementType(NordvestLanguage)
    }

    override fun createLexer(project: Project?): Lexer = NordvestLexer()

    override fun createParser(project: Project?): PsiParser = PsiParser { root, builder ->
        val file = builder.mark()
        while (!builder.eof()) builder.advanceLexer()
        file.done(root)
        builder.treeBuilt
    }

    override fun getFileNodeType(): IFileElementType = FILE
    override fun getWhitespaceTokens(): TokenSet = NordvestTokenTypes.WHITESPACE_SET
    override fun getCommentTokens(): TokenSet = NordvestTokenTypes.COMMENTS
    override fun getStringLiteralElements(): TokenSet = NordvestTokenTypes.STRINGS
    override fun createElement(node: ASTNode): PsiElement = ASTWrapperPsiElement(node)
    override fun createFile(viewProvider: FileViewProvider): PsiFile = NordvestFile(viewProvider)
    override fun spaceExistenceTypeBetweenTokens(left: ASTNode?, right: ASTNode?) = ParserDefinition.SpaceRequirements.MAY
}
