package top.mcfpp.intellij.lang;

import com.intellij.lang.refactoring.NamesValidator;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/** Refactoring takes a canonical name and renders its source spelling when applying edits. */
public final class McfppNamesValidator implements NamesValidator {
    @Override
    public boolean isKeyword(@NotNull String name, @Nullable Project project) {
        return false;
    }

    @Override
    public boolean isIdentifier(@NotNull String name, @Nullable Project project) {
        return McfppNames.isRepresentable(name);
    }
}
