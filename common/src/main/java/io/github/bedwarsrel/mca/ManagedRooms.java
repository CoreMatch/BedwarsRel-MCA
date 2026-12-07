package io.github.bedwarsrel.mca;

import io.github.bedwarsrel.BedwarsRel;
import io.github.bedwarsrel.game.Game;
import io.github.bedwarsrel.game.GameState;
import io.github.bedwarsrel.game.Team;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.logging.Logger;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

/** Coordinates Arena-owned rooms. Bukkit room and player state is main-thread only. */
final class ManagedRooms {

  private final BedwarsRel plugin;
  private final String server;
  private final String roomsUrl;
  private final ReportTransport transport;
  private final TokenProvider tokens;
  private final ExecutorService worker;
  private final int timeout;
  private final Logger log;
  private final Map<String, Slot> slots = new HashMap<String, Slot>();
  private final BukkitTask task;
  private boolean syncing;

  ManagedRooms(BedwarsRel plugin, String server, String roomsUrl, ReportTransport transport,
      TokenProvider tokens, ExecutorService worker, int timeout, Logger log) {
    this.plugin = plugin;
    this.server = server;
    this.roomsUrl = roomsUrl;
    this.transport = transport;
    this.tokens = tokens;
    this.worker = worker;
    this.timeout = timeout;
    this.log = log;
    this.task = new BukkitRunnable() {
      @Override
      public void run() {
        sync();
      }
    }.runTaskTimer(plugin, 1L, 20L);
  }

  void close() {
    this.task.cancel();
  }

  boolean admit(Game game, Player player, RoomAssignmentService.Decision assignment) {
    if (!this.server.equals(assignment.server) || assignment.groupId <= 0) {
      return false;
    }
    Team team = teamFor(game, assignment.team);
    if (team == null) {
      this.log.warning("No BedWars team mapping for room " + game.getName() + ": " + assignment.team);
      return false;
    }
    Slot slot = this.slots.get(game.getName());
    if (slot == null && "waiting".equals(assignment.roomState)) {
      slot = new Slot(game, assignment.groupId);
      this.slots.put(game.getName(), slot);
    }
    if (slot == null || slot.group != assignment.groupId || slot.cleaned || slot.needsRecovery) {
      return false;
    }
    if ("running".equals(assignment.roomState)) {
      return slot.started && game.rejoinArenaPlayer(player, team);
    }
    if (slot.started || (slot.state != null && !"waiting".equals(slot.state.state)
        && !"starting".equals(slot.state.state))) {
      return false;
    }
    return game.joinArenaPlayer(player, team);
  }

  private Team teamFor(Game game, String label) {
    if (label == null) {
      return null;
    }
    String name = this.plugin.getConfig().getString(
        "match-reporting.team-mapping." + game.getName() + "." + label);
    return name == null ? null : game.getTeams().get(name);
  }

  long groupFor(Game game) {
    Slot slot = this.slots.get(game.getName());
    return slot == null ? 0L : slot.group;
  }

  boolean allPresent(Game game) {
    Slot slot = this.slots.get(game.getName());
    return slot != null && slot.state != null && slot.state.ready && !slot.cleaned
        && slot.departureSerial == slot.acceptedDeparture
        && ("waiting".equals(slot.state.state) || "starting".equals(slot.state.state))
        && present(game).size() == slot.state.rosterSize;
  }

  boolean allowStart(Game game) {
    Slot slot = this.slots.get(game.getName());
    if (!allPresent(game) || slot.started) {
      return false;
    }
    if ("starting".equals(slot.state.state)) {
      return true;
    }
    slot.startRequested = true;
    return false;
  }

  void onDeparture(Game game) {
    Slot slot = this.slots.get(game.getName());
    if (slot != null && !slot.started && !slot.cleaned) {
      slot.departureSerial++;
      slot.startRequested = false;
    }
  }

  void onStarted(Game game) {
    Slot slot = this.slots.get(game.getName());
    if (slot != null) {
      slot.started = true;
      slot.startRoster = present(game);
      slot.startRequested = false;
    }
  }

  boolean deferReport(Game game, MatchSummary summary) {
    Slot slot = this.slots.get(game.getName());
    if (slot == null) {
      return false;
    }
    slot.pendingReport = summary;
    return true;
  }

  void onReset(Game game) {
    Slot slot = this.slots.get(game.getName());
    if (slot != null) {
      slot.cleaned = true;
    }
  }

  private static TreeSet<String> present(Game game) {
    TreeSet<String> players = new TreeSet<String>();
    for (Player player : game.getTeamPlayers()) {
      if (player.isOnline() && !game.isSpectator(player)) {
        players.add(player.getUniqueId().toString());
      }
    }
    return players;
  }

  private void sync() {
    if (this.syncing) {
      return;
    }
    final List<Event> events = new ArrayList<Event>();
    for (Slot slot : this.slots.values()) {
      Event event = nextEvent(slot);
      if (event != null) {
        events.add(event);
      }
    }
    this.syncing = true;
    try {
      this.worker.execute(new Runnable() {
        @Override
        public void run() {
          final List<State> updates = new ArrayList<State>();
          boolean complete = false;
          try {
            Map<String, String> headers = new HashMap<String, String>();
            headers.put("Authorization", tokens.getAuthorizationHeader());
            for (Event event : events) {
              ReportTransport.Response response = transport.post(roomsUrl + "/events",
                  "application/json", event.body.getBytes(StandardCharsets.UTF_8), headers, timeout);
              if (response.getStatus() == 200) {
                updates.add(State.parse(data(response).asObject()));
              }
            }
            ReportTransport.Response response = transport.get(roomsUrl, headers, timeout);
            MatchReportPayload.JsonArray rows = data(response).asArray();
            if (rows == null) {
              throw new IOException("missing room inventory");
            }
            // The inventory is newer than the preceding event acknowledgements.
            updates.clear();
            for (int i = 0; i < rows.size(); i++) {
              updates.add(State.parse(rows.getObject(i)));
            }
            complete = true;
          } catch (IOException | MatchReportPayload.JsonParseException e) {
            log.warning("MatchCore BedWars room synchronization failed: " + e.getMessage());
          } finally {
            final boolean inventoryRead = complete;
            new BukkitRunnable() {
              @Override
              public void run() {
                syncing = false;
                apply(updates, events, inventoryRead);
              }
            }.runTask(plugin);
          }
        }
      });
    } catch (RejectedExecutionException e) {
      this.syncing = false;
    }
  }

  private Event nextEvent(Slot slot) {
    if (slot.state == null) {
      return null;
    }
    String state = slot.state.state;
    if (slot.needsRecovery && !slot.state.reset && !slot.state.template
        && ("starting".equals(state) || "running".equals(state) || "finished".equals(state))) {
      return new Event(slot, "recovery", new TreeSet<String>(), new TreeSet<String>());
    }
    if (slot.started && "starting".equals(state)) {
      return new Event(slot, "started", slot.startRoster, new TreeSet<String>());
    }
    if (slot.cleaned && !slot.state.reset) {
      return new Event(slot, "reset", new TreeSet<String>(), new TreeSet<String>());
    }
    if (slot.cleaned || "finished".equals(state) || "cancelled".equals(state)) {
      return null;
    }
    TreeSet<String> players = present(slot.game);
    TreeSet<String> reconnectable = slot.game.getArenaReconnectableIds();
    if (slot.startRequested && allPresent(slot.game)) {
      return new Event(slot, "start", players, reconnectable);
    }
    String fingerprint = players.toString() + reconnectable.toString();
    if (!fingerprint.equals(slot.presence) || slot.departureSerial != slot.acceptedDeparture) {
      return new Event(slot, "presence", players, reconnectable);
    }
    return null;
  }

  private void apply(List<State> updates, List<Event> events, boolean inventoryRead) {
    Map<String, State> inventory = new HashMap<String, State>();
    for (State update : updates) {
      inventory.put(update.room, update);
    }
    for (Event event : events) {
      State update = inventory.get(event.room);
      Slot slot = this.slots.get(event.room);
      if (slot != null && update != null && event.group == update.group
          && event.revision + 1 == update.revision && "presence".equals(event.action)) {
        slot.presence = event.fingerprint;
        slot.acceptedDeparture = event.departureSerial;
      }
    }
    if (inventoryRead) {
      this.slots.values().removeIf(slot -> slot.cleaned && !inventory.containsKey(slot.game.getName()));
    }
    for (State state : inventory.values()) {
      Game game = this.plugin.getGameManager().getGame(state.room);
      if (game == null) {
        continue;
      }
      Slot slot = this.slots.get(state.room);
      if (slot == null || slot.group != state.group) {
        if (slot != null && !slot.cleaned) {
          this.log.warning("BedWars room still contains an older group: " + state.room);
          continue;
        }
        slot = new Slot(game, state.group);
        slot.needsRecovery = "running".equals(state.state) || "starting".equals(state.state)
            || "finished".equals(state.state);
        this.slots.put(state.room, slot);
      }
      if (slot.state != null && state.revision < slot.state.revision) {
        continue;
      }
      slot.state = state;
      if (state.template) {
        restoreTemplate(slot, game);
        continue;
      }
      if ("cancelled".equals(state.state)) {
        if (!slot.cleaned && game.getState() != GameState.STOPPED) {
          for (Player player : game.getPlayers()) {
            player.sendMessage(ChatColor.RED + "This BedWars match was cancelled. Return to Arena to queue again.");
          }
          game.resetArenaRoom();
          slot.cleaned = true;
        }
        continue;
      }
      if ("running".equals(state.state) && slot.pendingReport != null) {
        MatchReportService reports = MatchReportService.getInstance();
        if (reports != null && reports.submit(slot.pendingReport)) {
          slot.pendingReport = null;
        }
      }
      if (!slot.started && "starting".equals(state.state) && !slot.needsRecovery && allPresent(game)) {
        game.start(this.plugin.getServer().getConsoleSender());
      } else if ("waiting".equals(state.state) && game.isStartable()) {
        game.ensureLobbyCountdown();
      }
      if (slot.started && game.getState() == GameState.RUNNING && !game.getCycle().isEndGameRunning()) {
        game.getCycle().checkGameOver();
      }
    }
  }

  private void restoreTemplate(Slot slot, Game game) {
    long now = System.currentTimeMillis();
    if (slot.cleaned || slot.restoring || now < slot.retryRestoreAt) {
      return;
    }
    slot.retryRestoreAt = now + 10000L;
    final ArenaWorldTemplate template;
    try {
      template = new ArenaWorldTemplate(this.plugin, game);
    } catch (IOException | RuntimeException failure) {
      this.log.warning("BedWars room remains reserved: " + failure.getMessage());
      return;
    }
    slot.restoring = true;
    try {
      this.worker.execute(() -> {
        try {
          template.stage();
          new BukkitRunnable() {
            @Override
            public void run() {
              try {
                if (slots.get(game.getName()) == slot && slot.state.template) {
                  slot.game = template.activate(plugin, game);
                  slot.cleaned = true;
                }
              } catch (IOException | RuntimeException failure) {
                log.warning("BedWars room remains reserved: " + failure.getMessage());
              } finally {
                slot.restoring = false;
                worker.execute(() -> discard(template));
              }
            }
          }.runTask(plugin);
        } catch (IOException | RuntimeException failure) {
          log.warning("Could not stage the BedWars world template: " + failure.getMessage());
          discard(template);
          new BukkitRunnable() {
            @Override
            public void run() {
              slot.restoring = false;
            }
          }.runTask(plugin);
        }
      });
    } catch (RejectedExecutionException ignored) {
      slot.restoring = false;
    }
  }

  private void discard(ArenaWorldTemplate template) {
    try {
      template.discardStaging();
    } catch (IOException failure) {
      this.log.warning("Could not clean the BedWars template staging folder: " + failure.getMessage());
    }
  }

  private static MatchReportPayload.JsonValue data(ReportTransport.Response response)
      throws IOException, MatchReportPayload.JsonParseException {
    if (response.getStatus() != 200) {
      throw new IOException("Arena returned HTTP " + response.getStatus());
    }
    MatchReportPayload.JsonObject body = MatchReportPayload.JsonParser.parseObject(response.getBody());
    MatchReportPayload.JsonValue value = body == null ? null : body.fields.get("data");
    if (value == null) {
      throw new IOException("missing Arena response data");
    }
    return value;
  }

  private static final class Slot {
    Game game;
    final long group;
    State state;
    boolean needsRecovery;
    boolean startRequested;
    boolean started;
    boolean cleaned;
    boolean restoring;
    long retryRestoreAt;
    long departureSerial;
    long acceptedDeparture;
    MatchSummary pendingReport;
    String presence;
    TreeSet<String> startRoster;

    Slot(Game game, long group) {
      this.game = game;
      this.group = group;
    }
  }

  private static final class State {
    String room;
    long group;
    long revision;
    String state;
    int rosterSize;
    boolean ready;
    boolean reset;
    boolean template;

    static State parse(MatchReportPayload.JsonObject data) throws IOException {
      if (data == null) {
        throw new IOException("invalid room state");
      }
      State result = new State();
      result.room = data.getString("room");
      result.group = data.getLong("group_id", 0L);
      result.revision = data.getLong("revision", -1L);
      result.state = data.getString("state");
      result.rosterSize = data.getInt("roster_size", 0);
      result.ready = Boolean.parseBoolean(data.getRaw("ready"));
      result.reset = Boolean.parseBoolean(data.getRaw("reset_confirmed"));
      result.template = Boolean.parseBoolean(data.getRaw("requires_template"));
      if (result.room == null || result.state == null || result.group <= 0 || result.revision < 0
          || result.rosterSize <= 0) {
        throw new IOException("incomplete room state");
      }
      return result;
    }
  }

  private static final class Event {
    final String room;
    final long group;
    final long revision;
    final String action;
    final String fingerprint;
    final String body;
    final long departureSerial;

    Event(Slot slot, String action, TreeSet<String> present, TreeSet<String> reconnectable) {
      this.room = slot.game.getName();
      this.group = slot.group;
      this.revision = slot.state.revision;
      this.action = action;
      this.departureSerial = slot.departureSerial;
      this.fingerprint = present.toString() + reconnectable.toString();
      this.body = "{\"group_id\":" + this.group + ",\"room\":\""
          + MatchReportPayload.escape(this.room) + "\",\"revision\":" + this.revision
          + ",\"event_id\":\"" + UUID.randomUUID() + "\",\"action\":\"" + action
          + "\",\"attendance_interrupted\":" + (slot.departureSerial != slot.acceptedDeparture)
          + ",\"present\":" + jsonIds(present) + ",\"reconnectable\":" + jsonIds(reconnectable) + "}";
    }

    private static String jsonIds(TreeSet<String> ids) {
      return ids.isEmpty() ? "[]" : "[\"" + String.join("\",\"", ids) + "\"]";
    }
  }
}
