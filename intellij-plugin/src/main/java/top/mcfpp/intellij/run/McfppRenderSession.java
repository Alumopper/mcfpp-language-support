package top.mcfpp.intellij.run;

import com.google.gson.*;
import com.intellij.util.execution.ParametersListUtil;
import top.mcfpp.language.ProjectConfiguration;
import top.mcfpp.api.resources.VanillaPacks;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/** A private pack copy and entry point for one interactive replay. */
final class McfppRenderSession implements AutoCloseable {
    final Path directory,pack;
    final String version,player;
    final List<Path> resourcePacks;
    private final List<Path> worldFixtures;
    private final McfppRenderWorkspace workspace;

    private McfppRenderSession(McfppRenderWorkspace workspace,Path pack,String version,String player,List<Path> resourcePacks,List<Path> worldFixtures) {
        this.workspace=workspace; this.directory=workspace.directory; this.pack=pack; this.version=version; this.player=player; this.resourcePacks=resourcePacks;
        this.worldFixtures=worldFixtures;
    }

    static String target(McfppRunConfiguration configuration) {
        if(configuration.task==McfppTask.BUILD) {
            if(configuration.renderFunction.isBlank()) throw new IllegalArgumentException("Select a render function (namespace:function).");
            return configuration.renderFunction.trim();
        }
        var args=ParametersListUtil.parse(configuration.arguments);
        String id=null;
        for(int i=0;i<args.size();i++) {
            if(args.get(i).equals("--tests") && i+1<args.size()) id=args.get(++i);
            else if(args.get(i).startsWith("--tests=")) id=args.get(i).substring(8);
        }
        if(id==null || id.isBlank() || id.contains("*")) throw new IllegalArgumentException("Select one MCFPP test to render using its gutter action or --tests namespace:function.");
        return id;
    }

    static Path metadata(Path output,boolean test) {
        return output.resolve(test ? "tests/mcfpp/compiled/preview/mcfpp.render.json" : "preview/mcfpp.render.json");
    }

    static JsonObject read(Path path) throws IOException {
        if(!Files.isRegularFile(path)) throw new IOException("MCFPP render preparation did not produce "+path);
        try { return JsonParser.parseString(Files.readString(path)).getAsJsonObject(); }
        catch(RuntimeException error) { throw new IOException("Invalid MCFPP render metadata: "+path,error); }
    }

    static McfppRenderSession prepare(Path root,Path output,boolean test,String target) throws IOException {
        var metadata=read(metadata(output,test));
        var sequence=new ArrayList<String>();
        JsonArray fixtures=null;
        if(test) {
            var selected=selectedTest(output,target);
            if(selected.has("disabled") && !selected.get("disabled").isJsonNull()) return null;
            for(var hook:selected.getAsJsonArray("before")) sequence.add(hook.getAsString());
            sequence.add(selected.get("function").getAsString());
            fixtures=selected.getAsJsonArray("worldFixtures");
            if(fixtures==null) fixtures=JsonParser.parseString(
                "[{\"players\":[{\"name\":\"MCFPPTest\",\"position\":[0,64,0]}]}]").getAsJsonArray();
        } else {
            sequence.add(resolveEntry(metadata,target));
        }
        Path source=Path.of(metadata.get("pack").getAsString());
        if(!Files.isRegularFile(source.resolve("pack.mcmeta"))) throw new IOException("Built render datapack is missing: "+source);
        var workspace=McfppRenderWorkspace.create(output);
        try {
        Path directory=workspace.directory;
        Path pack=directory.resolve("pack");
        String version=metadata.get("version").getAsString();
        if(!VanillaPacks.flatten(source,pack,VanillaPacks.Kind.DATAPACK,version)) copyTree(source,pack);
        Path wrapper=pack.resolve("data/mcfpp_render/function/entry.mcfunction");
        if(Files.exists(wrapper)) throw new IOException("Reserved render function already exists: mcfpp_render:entry");
        Files.createDirectories(wrapper.getParent());
        var text=new StringBuilder();
        if(test) text.append("scoreboard objectives add mcfpp_test dummy\nscoreboard players set #failures mcfpp_test 0\n");
        for(String function:sequence) {
            if (test) text.append("data modify storage mcfpp:system stack_frame prepend value {}\n");
            text.append("function ").append(function).append('\n');
            if (test) text.append("data remove storage mcfpp:system stack_frame[0]\n");
        }
        Files.writeString(wrapper,text);
        var packs=new ArrayList<Path>();
        String name=org.tomlj.Toml.parse(Files.readString(root.resolve("mcfpp.toml"))).getString("name");
        if(name==null) name=root.getFileName().toString();
        Path resources=source.getParent().resolve(name+"-resources");
        if(!Files.isDirectory(resources)) resources=output.resolve(name+"-resources");
        if(Files.isRegularFile(resources.resolve("pack.mcmeta"))) {
            Path copy=directory.resolve("resources");
            if(!VanillaPacks.flatten(resources,copy,VanillaPacks.Kind.RESOURCEPACK,version)) copyTree(resources,copy);
            packs.add(copy);
        }
        var worldFiles=new ArrayList<Path>();
        if(fixtures!=null) for(var fixture:fixtures) {
            Path path=directory.resolve("world-"+worldFiles.size()+".json");
            Files.writeString(path,fixture.toString());
            worldFiles.add(path);
        }
        return new McfppRenderSession(workspace,pack,version,test ? "MCFPPTest" : "MCFPPPreview",packs,worldFiles);
        } catch(IOException | RuntimeException failure) {
            try { workspace.close(); } catch(IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    static String resolveEntry(JsonObject metadata,String target) throws IOException {
        if (metadata.get("schema").getAsInt() != 2) throw new IOException("Unsupported MCFPP execution metadata schema.");
        var entries = metadata.getAsJsonObject("entrypoints");
        if (target.isBlank() && entries.size() == 1) return entries.entrySet().iterator().next().getValue().getAsString();
        if (entries.has(target)) return entries.get(target).getAsString();
        throw new IOException(target.isBlank() ? "Select an @Run function (namespace:function)."
                : "This build does not expose an @Run function named " + target + ".");
    }

    static JsonObject selectedTest(Path output,String target) throws IOException {
        for(var test:read(output.resolve("tests/mcfpp/discovery.json")).getAsJsonArray("tests"))
            if(test.getAsJsonObject().get("id").getAsString().equals(target)) return test.getAsJsonObject();
        throw new IOException("MCFPP test was not found: "+target);
    }

    List<String> viewportArguments(Path root,String assets,String extraPacks) throws IOException {
        var args=new ArrayList<>(List.of("viewport","--version",version,"--pack",pack.toString(),
            "--function","mcfpp_render:entry","--input-player",player,"--export-directory",workspace.exports.toString()));
        if(!worldFixtures.isEmpty()) args.add("--autoplay");
        if(worldFixtures.size()>1) args.addAll(List.of("--camera-player",player));
        for(Path fixture:worldFixtures) args.addAll(List.of("--world-fixture",fixture.toString()));
        if(!assets.isBlank()) { args.add("--minecraft-assets"); args.add(existingPath(root,assets).toString()); }
        for(Path path:resourcePacks) { args.add("--resource-pack"); args.add(path.toString()); }
        for(String path:extraPacks.lines().map(String::trim).filter(s -> !s.isEmpty()).toList()) {
            args.add("--resource-pack"); args.add(existingPath(root,path).toString());
        }
        return args;
    }

    Path lastLog() { return workspace.lastLog; }
    @Override public void close() throws IOException { workspace.close(); }

    private static Path existingPath(Path root,String path) throws IOException {
        Path resolved=root.resolve(path).toAbsolutePath().normalize();
        if(!Files.exists(resolved)) throw new IOException("Render asset path does not exist: "+resolved+". Configure it in Settings | Tools | MCFPP.");
        return resolved;
    }

    private static void copyTree(Path source,Path target) throws IOException {
        Files.walkFileTree(source,new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir,BasicFileAttributes attrs) throws IOException {
                if(Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
                Files.createDirectories(target.resolve(source.relativize(dir))); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file,BasicFileAttributes attrs) throws IOException {
                if(!attrs.isRegularFile()) throw new IOException("Cannot preview a linked or special file: "+file);
                Files.copy(file,target.resolve(source.relativize(file))); return FileVisitResult.CONTINUE;
            }
        });
    }
}
