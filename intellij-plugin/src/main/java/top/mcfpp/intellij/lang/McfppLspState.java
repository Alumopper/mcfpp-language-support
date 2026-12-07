package top.mcfpp.intellij.lang;

import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.Nullable;

/** Uses the optional LSP integration service without linking the core plugin to IntelliJ LSP classes. */
public final class McfppLspState {
    private McfppLspState() {}

    public static boolean isRunning(@Nullable Project project) {
        if (project == null || project.isDisposed()) return false;
        var documentation = project.getService(McfppRemoteDocumentation.class);
        return documentation != null && documentation.isAvailable();
    }
}
