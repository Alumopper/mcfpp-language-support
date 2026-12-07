package top.mcfpp.intellij.shader;

import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.vfs.JarFileSystem;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.psi.*;
import top.mcfpp.language.shader.ShaderAnalysis;

import java.nio.file.Path;

public final class ShaderNavigation implements GotoDeclarationHandler {
    static ShaderAnalysis.Information information(PsiFile file, int offset) {
        var input = IdeaShaderEditor.input(file, file.getText());
        if (input == null) return null;
        var document = IdeaShaderEditor.get(file.getProject()).open(input);
        return document == null ? null : document.information(offset, IdeaShaderEditor.locale());
    }

    @Override public PsiElement[] getGotoDeclarationTargets(PsiElement source, int offset, Editor editor) {
        if (source == null || source.getContainingFile() == null) return null;
        var file = source.getContainingFile();
        var info = information(file, offset);
        if (info == null || info.destination() == null) return null;
        var target = info.destination();
        var virtual = LocalFileSystem.getInstance().findFileByNioFile(Path.of(target.path()));
        if (virtual == null) return null;
        if (target.entry() != null) {
            var root = JarFileSystem.getInstance().getJarRootForLocalFile(virtual);
            if (root == null) return null;
            virtual = root.findFileByRelativePath(target.entry());
        }
        if (virtual == null) return null;
        var destination = PsiManager.getInstance(file.getProject()).findFile(virtual);
        if (destination == null) return null;
        var element = target.offset() == 0 ? destination : destination.findElementAt(target.offset());
        return new PsiElement[]{element == null ? destination : element};
    }
}
