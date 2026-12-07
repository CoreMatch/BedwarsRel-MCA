package io.github.bedwarsrel.mca;

import io.github.bedwarsrel.BedwarsRel;
import io.github.bedwarsrel.game.Game;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.WorldCreator;

/** Restores dedicated Arena worlds from administrator-provisioned world folders. */
final class ArenaWorldTemplate {

  private final String worldName;
  private final Path template;
  private final Path live;
  private final Path staging;
  private final Path backup;

  ArenaWorldTemplate(BedwarsRel plugin, Game game) throws IOException {
    World world = game.getRegion().getWorld();
    this.worldName = world.getName();
    if (Bukkit.getWorlds().get(0).equals(world) || !world.getPlayers().isEmpty()) {
      throw new IOException("template recovery requires an empty, non-default world");
    }
    for (Game other : plugin.getGameManager().getGames()) {
      if (other != game && ((other.getRegion() != null && world.equals(other.getRegion().getWorld()))
          || (other.getLobby() != null && world.equals(other.getLobby().getWorld())))) {
        throw new IOException("template recovery requires a dedicated world for " + game.getName());
      }
    }
    String folder = plugin.getConfig().getString(
        "match-reporting.world-templates." + game.getName(), "");
    if (!folder.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
      throw new IOException("configure a template folder for " + game.getName());
    }
    Path templates = plugin.getDataFolder().toPath().resolve("arena-templates").toRealPath();
    Path source = templates.resolve(folder);
    if (Files.isSymbolicLink(source)) {
      throw new IOException("arena template cannot be a symlink");
    }
    this.template = source.toRealPath();
    Path worldPath = world.getWorldFolder().toPath();
    if (Files.isSymbolicLink(worldPath)) {
      throw new IOException("arena world cannot be a symlink");
    }
    this.live = worldPath.toRealPath();
    if (this.template.startsWith(this.live) || this.live.startsWith(this.template)
        || !Files.isRegularFile(this.template.resolve("level.dat"), LinkOption.NOFOLLOW_LINKS)
        || !Files.isDirectory(this.template.resolve("region"), LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException("the arena template must be a separate Minecraft world folder");
    }
    UUID suffix = UUID.randomUUID();
    this.staging = this.live.resolveSibling(".mca-stage-" + this.worldName + "-" + suffix);
    this.backup = this.live.resolveSibling(".mca-backup-" + this.worldName + "-" + suffix);
  }

  /** Background thread: do all copying before touching the running world. */
  void stage() throws IOException {
    Files.walkFileTree(this.template, new SimpleFileVisitor<Path>() {
      @Override
      public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
        Path relative = template.relativize(dir);
        String name = relative.toString();
        if (name.equals("playerdata") || name.equals("stats") || name.equals("advancements")) {
          return FileVisitResult.SKIP_SUBTREE;
        }
        Files.createDirectory(staging.resolve(relative));
        return FileVisitResult.CONTINUE;
      }

      @Override
      public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
        if (!attrs.isRegularFile()) {
          throw new IOException("arena template includes a non-regular file: " + file.getFileName());
        }
        String name = file.getFileName().toString();
        if (!name.equals("uid.dat") && !name.equals("session.lock")) {
          Files.copy(file, staging.resolve(template.relativize(file)));
        }
        return FileVisitResult.CONTINUE;
      }
    });
  }

  /** Bukkit main thread: atomically replace the folder, keeping the previous world for recovery. */
  Game activate(BedwarsRel plugin, Game previous) throws IOException {
    World old = Bukkit.getWorld(this.worldName);
    if (old == null || !old.getPlayers().isEmpty() || old != previous.getRegion().getWorld()) {
      throw new IOException("the arena world changed while the template was prepared");
    }
    WorldCreator creator = new WorldCreator(this.worldName)
        .environment(old.getEnvironment()).type(old.getWorldType());
    if (!Bukkit.unloadWorld(old, false)) {
      throw new IOException("Bukkit refused to unload the arena world");
    }
    boolean backedUp = false;
    boolean replaced = false;
    try {
      Files.move(this.live, this.backup, StandardCopyOption.ATOMIC_MOVE);
      backedUp = true;
      Files.move(this.staging, this.live, StandardCopyOption.ATOMIC_MOVE);
      replaced = true;
      if (creator.createWorld() == null) {
        throw new IOException("Bukkit could not load the restored arena world");
      }
      Game restored = plugin.getGameManager().reloadArena(previous);
      if (restored == null || restored.getRegion().getWorld() != Bukkit.getWorld(this.worldName)) {
        throw new IOException("the BedWars room could not load the restored arena");
      }
      return restored;
    } catch (IOException | RuntimeException failure) {
      World failed = Bukkit.getWorld(this.worldName);
      if (failed != null && !Bukkit.unloadWorld(failed, false)) {
        throw new IOException("arena restore failed and Bukkit could not unload the replacement", failure);
      }
      if (replaced) {
        Files.move(this.live, this.staging, StandardCopyOption.ATOMIC_MOVE);
      }
      if (backedUp) {
        Files.move(this.backup, this.live, StandardCopyOption.ATOMIC_MOVE);
      }
      creator.createWorld();
      plugin.getGameManager().reloadArena(previous);
      throw new IOException("arena restore failed; the room remains reserved", failure);
    }
  }

  void discardStaging() throws IOException {
    if (!Files.exists(this.staging)) {
      return;
    }
    Files.walkFileTree(this.staging, new SimpleFileVisitor<Path>() {
      @Override
      public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
        Files.delete(file);
        return FileVisitResult.CONTINUE;
      }

      @Override
      public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
        if (error != null) {
          throw error;
        }
        Files.delete(dir);
        return FileVisitResult.CONTINUE;
      }
    });
  }
}
