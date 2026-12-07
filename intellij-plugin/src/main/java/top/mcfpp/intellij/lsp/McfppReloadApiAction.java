package top.mcfpp.intellij.lsp;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.project.DumbAwareAction;
import com.intellij.platform.lsp.api.LspServerManager;
import org.jetbrains.annotations.NotNull;

public final class McfppReloadApiAction extends DumbAwareAction {
    public McfppReloadApiAction() {
        super("Reload MCFPP API", "Reload API metadata from the selected compiler JAR", AllIcons.Actions.Refresh);
    }

    @Override
    public void actionPerformed(@NotNull AnActionEvent event) {
        var project = event.getProject();
        if (project != null && !project.isDisposed()) {
            LspServerManager.getInstance(project).stopAndRestartIfNeeded(McfppLspIntegrationProvider.class);
        }
    }
}
