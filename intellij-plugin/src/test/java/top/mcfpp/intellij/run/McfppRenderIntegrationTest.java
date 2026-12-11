package top.mcfpp.intellij.run;

import com.intellij.execution.RunManager;
import com.intellij.execution.configurations.ConfigurationTypeUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import org.jdom.Element;
import javax.swing.*;
import java.nio.file.Files;
import java.nio.file.Path;

public final class McfppRenderIntegrationTest extends BasePlatformTestCase {
    private McfppRunConfiguration configuration(McfppTask task) {
        var type=ConfigurationTypeUtil.findConfigurationType(McfppRunConfigurationType.class);
        var settings=RunManager.getInstance(getProject()).createConfiguration("Execution test",type);
        var configuration=(McfppRunConfiguration)settings.getConfiguration();
        configuration.task=task;
        return configuration;
    }

    public void testHeadlessConsoleOpensOnProgramOutputAndKeepsCompilationAvailable() {
        var factory=com.intellij.execution.filters.TextConsoleBuilderFactory.getInstance();
        var view=new McfppExecutionConsole(factory.createBuilder(getProject()).getConsole(),
            factory.createBuilder(getProject()).getConsole(),false,true);
        try {
            var tabs=(JTabbedPane)((JPanel)view.getComponent()).getComponent(0);
            assertEquals("Program Output",tabs.getTitleAt(tabs.getSelectedIndex()));
            view.showCompilation();
            assertEquals("Compilation",tabs.getTitleAt(tabs.getSelectedIndex()));
            view.showRuntime();
            assertEquals("Program Output",tabs.getTitleAt(tabs.getSelectedIndex()));
        } finally { com.intellij.openapi.util.Disposer.dispose(view); }
    }

    public void testHeadlessRunPersistsItsLevelAndReusesTheNormalPack() throws Exception {
        var configuration=configuration(McfppTask.RUN);
        configuration.projectPath=java.nio.file.Path.of("../../MCFPP/examples/display-animation").toAbsolutePath().normalize().toString();
        configuration.runFunction="demo:main";
        configuration.arguments="-O0";
        configuration.optimizationLevel=2;
        var state=new Element("configuration");
        configuration.writeExternal(state);
        var restored=configuration.clone();
        restored.optimizationLevel=null;
        restored.runFunction="";
        restored.readExternal(state);
        assertEquals(Integer.valueOf(2),restored.optimizationLevel);
        assertEquals("demo:main",restored.runFunction);
        var args=restored.commandLine().getParametersList().getList();
        assertTrue(args.contains("--optimization-level=2"));
        assertTrue(args.contains("--run-info"));
        assertTrue(args.contains("--reuse-build"));
        assertFalse(args.contains("-O0") || args.contains("--no-reuse-build") || args.contains("--render-info"));
        restored.arguments="--no-reuse-build";
        args=restored.commandLine().getParametersList().getList();
        assertTrue(args.contains("--no-reuse-build"));
        assertFalse(args.contains("--reuse-build"));
    }

    public void testRenderConfigurationPersistsAndBuildEnablesMetadata() throws Exception {
        var configuration=configuration(McfppTask.BUILD);
        configuration.render=true; configuration.renderFunction="demo:main";
        configuration.projectPath=java.nio.file.Path.of("../../MCFPP/examples/display-animation").toAbsolutePath().normalize().toString();
        var state=new Element("configuration"); configuration.writeExternal(state);
        var restored=configuration.clone(); restored.render=false; restored.renderFunction=""; restored.readExternal(state);
        assertTrue(restored.render); assertEquals("demo:main",restored.renderFunction);
        assertTrue(restored.commandLine().getParametersList().getList().contains("--render-info"));
        assertFalse(restored.commandLine().getParametersList().getList().contains("--debug-info"));
        assertTrue(restored.commandLine().getParametersList().getList().contains("--reuse-build"));
        restored.arguments="--no-reuse-build";
        assertFalse(restored.commandLine().getParametersList().getList().contains("--reuse-build"));
        assertFalse(new top.mcfpp.intellij.debug.McfppDebugRunner().canRun("Debug",restored));
    }

    public void testRenderOutputChannelsRemainSeparate() throws Exception {
        var configuration=configuration(McfppTask.BUILD);
        var service=getProject().getService(top.mcfpp.intellij.project.McfppProjectService.class);
        service.acquire();
        var handler=new McfppExecutionProcessHandler(configuration,service);
        var compiler=new StringBuilder(); var dsb=new StringBuilder();
        handler.addProcessListener(new com.intellij.execution.process.ProcessAdapter() {
            @Override public void onTextAvailable(com.intellij.execution.process.ProcessEvent event,com.intellij.openapi.util.Key type) { compiler.append(event.getText()); }
        });
        handler.runtime().addProcessListener(new com.intellij.execution.process.ProcessAdapter() {
            @Override public void onTextAvailable(com.intellij.execution.process.ProcessEvent event,com.intellij.openapi.util.Key type) { dsb.append(event.getText()); }
        });
        handler.notifyTextAvailable("compiled",com.intellij.execution.process.ProcessOutputTypes.STDOUT);
        handler.runtime().notifyTextAvailable("tick",com.intellij.execution.process.ProcessOutputTypes.STDOUT);
        assertEquals("compiled",compiler.toString()); assertEquals("tick",dsb.toString());
    }

    public void testTestRenderingRequiresOneCase() {
        var configuration=configuration(McfppTask.TEST);
        configuration.arguments="--tests demo:sample";
        assertEquals("demo:sample",McfppRenderSession.target(configuration));
        configuration.arguments="--tests=demo:*";
        try { McfppRenderSession.target(configuration); fail("Wildcard test was accepted"); }
        catch(IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("Select one")); }
    }

    public void testTestRenderPassesFixturesAndAutoplayToViewport() throws Exception {
        Path root=com.intellij.openapi.util.io.FileUtil.createTempDirectory("mcfpp-render",null,true).toPath();
        Path output=Files.createDirectories(root.resolve("build"));
        Path pack=Files.createDirectories(output.resolve("test-pack"));
        Files.writeString(root.resolve("mcfpp.toml"),"schema = 1\nname = \"test-pack\"\n");
        Files.writeString(pack.resolve("pack.mcmeta"),"""
                {"pack":{"pack_format":81,"description":"render integration fixture"}}
                """);
        Path metadata=McfppRenderSession.metadata(output,true);
        Files.createDirectories(metadata.getParent());
        var index=new com.google.gson.JsonObject();
        index.addProperty("version","1.21.8");
        index.addProperty("pack",pack.toString());
        Files.writeString(metadata,index.toString());
        Files.writeString(output.resolve("tests/mcfpp/discovery.json"),"""
                {"tests":[{"id":"demo:sample","function":"demo:sample","before":["demo:setup"],"after":["demo:cleanup"],
                "worldFixtures":[{"players":[{"name":"MCFPPTest","position":[0,64,0]}]},
                                  {"players":[{"name":"MCFPPTest","position":[8,70,4],"yaw":90}]}]}]}
                """);
        try(var session=McfppRenderSession.prepare(root,output,true,"demo:sample")) {
            assertNotNull(session);
            var arguments=session.viewportArguments(root,"","");
            assertTrue(arguments.contains("--autoplay"));
            assertEquals("MCFPPTest",arguments.get(arguments.indexOf("--camera-player")+1));
            assertEquals(2,java.util.Collections.frequency(arguments,"--world-fixture"));
            Path fixture=Path.of(arguments.get(arguments.lastIndexOf("--world-fixture")+1));
            assertTrue(fixture.startsWith(session.directory));
            var config=McfppRenderSession.read(fixture);
            assertEquals(90,config.getAsJsonArray("players").get(0).getAsJsonObject().get("yaw").getAsInt());
            String script=Files.readString(session.pack.resolve("data/mcfpp_render/function/entry.mcfunction"));
            assertTrue(script.indexOf("function demo:setup") < script.indexOf("function demo:sample"));
        }
    }

    public void testManualRunUsesTheCompilerEntrypoint() throws Exception {
        var metadata = com.google.gson.JsonParser.parseString("""
                {"schema":2,"entrypoints":{"dio:preview":"mcfpp:run/dio/preview"}}
                """).getAsJsonObject();
        assertEquals("mcfpp:run/dio/preview", McfppRenderSession.resolveEntry(metadata, "dio:preview"));
        assertEquals("mcfpp:run/dio/preview", McfppRenderSession.resolveEntry(metadata, ""));
        try {
            McfppRenderSession.resolveEntry(metadata, "dio:helper");
            fail("An unannotated source function was accepted");
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("@Run"));
        }
    }

    public void testEditorUpdatesRenderControlsAndPersistsTarget() throws Exception {
        var configuration=configuration(McfppTask.BUILD);
        var editor=new McfppRunSettingsEditor(getProject());
        try {
            var panel=editor.createEditor(); editor.resetEditorFrom(configuration);
            JCheckBox render=null;
            for(var child:panel.getComponents()) if(child instanceof JCheckBox box && box.getText().equals("Open DSB render window")) render=box;
            assertNotNull(render); assertTrue(render.isEnabled()); render.doClick();
            editor.applyEditorTo(configuration); assertTrue(configuration.render);
            configuration.task=McfppTask.LINT; editor.resetEditorFrom(configuration); assertFalse(render.isEnabled());
        } finally { editor.disposeEditor(); }
    }
}
