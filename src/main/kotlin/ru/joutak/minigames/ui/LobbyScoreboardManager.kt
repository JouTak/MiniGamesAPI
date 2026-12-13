package ru.joutak.minigames.ui

import io.papermc.paper.scoreboard.numbers.NumberFormat
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.ChatColor
import org.bukkit.entity.Player
import org.bukkit.scoreboard.DisplaySlot
import org.bukkit.scoreboard.Objective
import org.bukkit.scoreboard.Scoreboard
import org.bukkit.configuration.file.YamlConfiguration
import ru.joutak.minigames.MiniGamesCore
import ru.joutak.minigames.config.ConfigKeys
import ru.joutak.minigames.config.Messages
import ru.joutak.minigames.domain.GameInstance
import ru.joutak.minigames.managers.MatchmakingManager
import ru.joutak.minigames.tournament.TournamentManager
import ru.joutak.minigames.tournament.qualifier.TournamentQualifierManager
import java.util.UUID

/**
 * Lobby-only sidebar scoreboard.
 *
 * Visible to all players in lobby (i.e., not participating in started matches).
 * Shows teams + their current rosters for the next (or player's) match.
 */
object LobbyScoreboardManager {

    private const val OBJECTIVE_NAME = "mgLobby"

    private data class BoardState(
        val board: Scoreboard,
        val objective: Objective,
        val previous: Scoreboard,
        var lastEntries: Set<String> = emptySet()
    )

    private val states = mutableMapOf<UUID, BoardState>()
    private var taskId: Int? = null

    private var cachedApiYaml: YamlConfiguration? = null
    private var cachedApiYamlMtime: Long = -1L

    // 15 lines max; use invisible legacy color codes as unique tails.
    private val uniqueTails: List<String> = ChatColor.values().filter { it.isColor }.map { it.toString() }

    fun start() {
        if (taskId != null) return
        taskId = Bukkit.getScheduler().runTaskTimer(
            MiniGamesCore.plugin,
            Runnable { updateAll() },
            20L,
            10L
        ).taskId
    }

    fun stop() {
        taskId?.let { Bukkit.getScheduler().cancelTask(it) }
        taskId = null

        Bukkit.getOnlinePlayers().forEach { remove(it) }
        states.clear()
    }

    fun updateAll() {
        // remove stale states
        states.keys.removeIf { Bukkit.getPlayer(it) == null }

        Bukkit.getOnlinePlayers().forEach { p ->
            if (p.gameMode == GameMode.SPECTATOR || MatchmakingManager.isPlayerInStartedGame(p.uniqueId)) {
                remove(p)
            } else {
                ensure(p)
                update(p)
            }
        }
    }

    fun ensure(player: Player) {
        if (player.gameMode == GameMode.SPECTATOR) {
            remove(player)
            return
        }

        if (states.containsKey(player.uniqueId)) return

        val mgr = Bukkit.getScoreboardManager() ?: return
        val previous = player.scoreboard
        val board = mgr.newScoreboard

        @Suppress("DEPRECATION")
        val objective = board.registerNewObjective(
            OBJECTIVE_NAME,
            "dummy",
            colorize(Messages.getString("ui.lobby.scoreboard.title") ?: "&bITMOcraft &fminiGAMES")
        )
        objective.displaySlot = DisplaySlot.SIDEBAR
        objective.numberFormat(NumberFormat.blank())

        states[player.uniqueId] = BoardState(board, objective, previous)
        player.scoreboard = board
    }

    fun remove(player: Player) {
        val state = states.remove(player.uniqueId) ?: return
        if (player.scoreboard == state.board) {
            player.scoreboard = state.previous
        }
    }

    private fun update(player: Player) {
        val state = states[player.uniqueId] ?: return
        if (player.scoreboard != state.board) {
            // another plugin replaced scoreboard; do not fight
            states.remove(player.uniqueId)
            return
        }

        val lines = buildLines(player)

        // Simple + robust: rebuild entries each update.
        state.lastEntries.forEach { state.board.resetScores(it) }
        val newEntries = LinkedHashSet<String>()

        var score = lines.size
        lines.forEachIndexed { idx, raw ->
            val entry = uniqueEntry(colorize(raw), idx)
            newEntries.add(entry)
            state.objective.getScore(entry).score = score
            score--
        }

        state.lastEntries = newEntries
    }

    private fun buildLines(player: Player): List<String> {
        val modeDisplay = MiniGamesCore.configuration.get(ConfigKeys.MODE_DISPLAY_NAME)
        val yaml = getApiYaml()
        val basePlaceholders = mapOf(
            "mode_display" to modeDisplay,
            "nick" to player.name
        )

        val lines = mutableListOf<String>()

        lines += formatLine(
            key = "ui.lobby.scoreboard.lines.server",
            fallback = "&7Вы играете на &bITMOcraft &fminiGAMES",
            placeholders = basePlaceholders
        )
        lines += formatLine(
            key = "ui.lobby.scoreboard.lines.mode",
            fallback = "&7Режим: &e{mode_display}",
            placeholders = basePlaceholders
        )
        lines += formatLine(
            key = "ui.lobby.scoreboard.lines.nick",
            fallback = "&7Ваш ник: &a{nick}",
            placeholders = basePlaceholders
        )
        lines += formatLine(
            key = "ui.lobby.scoreboard.lines.ip",
            fallback = "&7IP: &6craft.itmo.ru",
            placeholders = basePlaceholders
        )

        val tournamentEnabled = MiniGamesCore.configuration.get(ConfigKeys.TOURNAMENT_ENABLED)
        val openSoloElo = tournamentEnabled && TournamentManager.isOpenSoloEloMode()
        val myTeamKey = if (tournamentEnabled) TournamentManager.getCachedTeamKey(player.uniqueId) else null

        if (tournamentEnabled && myTeamKey != null) {
            // Best-effort async refresh (rate-limited inside TournamentManager).
            TournamentManager.scheduleTeamUiRefresh(myTeamKey)
            val info = TournamentManager.getTeamUiInfo(myTeamKey)

            val maxOnline = MiniGamesCore.configuration.get(ConfigKeys.TOURNAMENT_MAX_ONLINE_PER_TEAM)
            val teamName = info.displayName?.takeIf { it.isNotBlank() }
                ?: TournamentManager.getParticipantDisplayName(myTeamKey)
                ?: myTeamKey
            val frStatus = if (info.forceReady) {
                Messages.getString("ui.lobby.scoreboard.tournament.forceready_on") ?: "&aON"
            } else {
                Messages.getString("ui.lobby.scoreboard.tournament.forceready_off") ?: "&cOFF"
            }
            val attempts = if (TournamentManager.isEloTournamentMode()) "∞" else (info.attemptsLeft?.toString() ?: "?")

            val eloInfo = TournamentQualifierManager.getTeamEloInfo(myTeamKey)
            val elo = eloInfo?.rating?.toString() ?: "?"
            val eloDelta = when (val d = eloInfo?.delta) {
                null -> ""
                0 -> ""
                else -> if (d > 0) "+$d" else d.toString()
            }
            val eloSuffix = if (eloDelta.isBlank()) "" else " ($eloDelta)"

            val tp = mapOf(
                "team_key" to myTeamKey,
                "team_name" to teamName,
                "online" to info.onlineCount.toString(),
                "max" to maxOnline.toString(),
                "attempts" to attempts,
                "forceready_status" to frStatus,
                "elo" to elo,
                "elo_suffix" to eloSuffix,
            )

            lines += "&8 "
            lines += formatLine(
                key = "ui.lobby.scoreboard.tournament.header",
                fallback = "&6Турнир",
                placeholders = tp
            )
            if (openSoloElo) {
                lines += formatLine(
                    key = "ui.lobby.scoreboard.tournament.solo_player",
                    fallback = "&7Игрок: &b{team_name}",
                    placeholders = tp
                )
                lines += formatLine(
                    key = "ui.lobby.scoreboard.tournament.solo_status",
                    fallback = "&7Elo: &d{elo}&7{elo_suffix}",
                    placeholders = tp
                )
            } else {
                lines += formatLine(
                    key = "ui.lobby.scoreboard.tournament.team",
                    fallback = "&7Команда: &b{team_name}",
                    placeholders = tp
                )
                lines += formatLine(
                    key = "ui.lobby.scoreboard.tournament.status",
                    fallback = "&7Онлайн: &e{online}&7/&e{max} &8| &7Попытки: &e{attempts} &8| &7Elo: &d{elo}&7{elo_suffix}",
                    placeholders = tp
                )
                lines += formatLine(
                    key = "ui.lobby.scoreboard.tournament.forceready",
                    fallback = "&7Forceready: {forceready_status}",
                    placeholders = tp
                )
            }
        }

        lines += "&8 "

        val instance = selectInstanceFor(player)
        if (instance == null) {
            lines += formatLine(
                key = "ui.lobby.scoreboard.empty",
                fallback = "&7Нет набора игроков",
                placeholders = basePlaceholders
            )
            return trimToSidebarLimit(lines)
        }

        if (instance.config.isSoloMode || openSoloElo) {
            val waitingPlayers = instance.teams.flatten()
            val maxPlayers = instance.config.maxPlayers

            lines += "&aОчередь &7(${waitingPlayers.size}/$maxPlayers)"
            if (waitingPlayers.isEmpty()) {
                lines += "&8- &7пусто"
            } else {
                lines += "&8- &f" + waitingPlayers.joinToString(", ") { it.name }.limitVisible(42)
            }

            return trimToSidebarLimit(lines)
        }

        val maxPerTeam = instance.config.playersPerTeam

        instance.teams.forEachIndexed { index, team ->
            val teamNumber = index + 1

            if (tournamentEnabled) {
                val teamKey = instance.getTournamentTeamKey(index)

                val rawName = when {
                    teamKey.isNullOrBlank() -> Messages.getString("ui.lobby.scoreboard.tournament.unassigned") ?: "&8—"
                    else -> TournamentManager.getCachedTeamDisplayName(teamKey) ?: teamKey
                }

                val cfgColor = parseTeamColor(yaml.getString("teamselect.teams.$teamNumber.color"))
                val coloredName = if (cfgColor != null) {
                    applyLeadingColor(colorize(rawName), cfgColor)
                } else {
                    rawName
                }

                val highlight = if (teamKey != null && myTeamKey != null && teamKey.equals(myTeamKey, ignoreCase = true)) {
                    "&e» "
                } else {
                    ""
                }

                val fr = if (teamKey != null && TournamentManager.isTeamForceReady(teamKey)) " &aFR" else ""

                val eloInfo = if (teamKey.isNullOrBlank()) null else TournamentQualifierManager.getTeamEloInfo(teamKey)
                val eloBadge = if (teamKey.isNullOrBlank()) {
                    ""
                } else if (eloInfo != null) {
                    val d = eloInfo.delta
                    val dStr = when {
                        d == null || d == 0 -> ""
                        d > 0 -> "+$d"
                        else -> d.toString()
                    }
                    val deltaPart = if (dStr.isBlank()) "" else "&7($dStr)"
                    " &8[&d${eloInfo.rating}&8]$deltaPart"
                } else {
                    " &8[&d?&8]"
                }

                val members = if (team.isEmpty()) {
                    "&7пусто"
                } else {
                    team.joinToString(", ") { it.name }.limitVisible(18)
                }

                lines += "$highlight$coloredName$eloBadge &7(${team.size}/$maxPerTeam)$fr &8- &f$members"
            } else {
                val teamName = resolveTeamName(yaml, teamNumber)

                lines += "$teamName &7(${team.size}/$maxPerTeam)"

                val membersLine = if (team.isEmpty()) {
                    "&8- &7пусто"
                } else {
                    "&8- &f" + team.joinToString(", ") { it.name }.limitVisible(32)
                }
                lines += membersLine
            }
        }

        return trimToSidebarLimit(lines)
    }

    private fun selectInstanceFor(player: Player): GameInstance? {
        val instances = MatchmakingManager.getActiveInstances().filter { !it.started }
        if (instances.isEmpty()) return null

        // Prefer the instance where this player is queued.
        val mine = instances.firstOrNull { inst ->
            inst.teams.any { t -> t.any { it.uniqueId == player.uniqueId } }
        }
        if (mine != null) return mine

        // Otherwise show the instance with most waiting players.
        return instances.maxByOrNull { it.teams.sumOf { team -> team.size } }
    }

    private fun formatLine(key: String, fallback: String, placeholders: Map<String, String>): String {
        val raw = Messages.getString(key) ?: fallback
        var out = raw
        placeholders.forEach { (k, v) -> out = out.replace("{$k}", v) }
        return out
    }

    private fun trimToSidebarLimit(lines: List<String>): List<String> {
        if (lines.size <= 15) return lines
        return lines.take(14) + "&7..."
    }

    private fun colorize(text: String): String = ChatColor.translateAlternateColorCodes('&', text)

    private fun uniqueEntry(colored: String, idx: Int): String {
        // Use legacy color codes as invisible unique tails.
        // This avoids box-glyph artifacts for unsupported zero-width Unicode.
        val tail = uniqueTails[idx % uniqueTails.size]
        return colored + ChatColor.RESET + tail
    }

    private fun getApiYaml(): YamlConfiguration {
        val file = MiniGamesCore.apiConfigFile
        val mtime = file.lastModified()
        val current = cachedApiYaml
        return if (current == null || mtime != cachedApiYamlMtime) {
            val loaded = YamlConfiguration.loadConfiguration(file)
            cachedApiYaml = loaded
            cachedApiYamlMtime = mtime
            loaded
        } else {
            current
        }
    }

    private fun resolveTeamName(yaml: YamlConfiguration, teamNumber: Int): String {
        val rawName = Messages.getString("ui.teamselect.teams.$teamNumber.name")
            ?: yaml.getString("teamselect.teams.$teamNumber.name")
            ?: "&fКоманда $teamNumber"

        val cfgColor = parseTeamColor(yaml.getString("teamselect.teams.$teamNumber.color"))
            ?: return rawName

        // Override leading color with the one from config (keep formatting like bold).
        val translated = ChatColor.translateAlternateColorCodes('&', rawName)
        return applyLeadingColor(translated, cfgColor)
    }

    private fun parseTeamColor(raw: String?): ChatColor? {
        val v = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null

        // Accept legacy codes like "&c" or "§c".
        if (v.length >= 2 && (v[0] == '&' || v[0] == ChatColor.COLOR_CHAR)) {
            val c = v[1]
            return ChatColor.getByChar(c)
        }

        return runCatching { ChatColor.valueOf(v.uppercase()) }.getOrNull()
    }

    private fun applyLeadingColor(text: String, color: ChatColor): String {
        var i = 0
        val formats = StringBuilder()

        while (i + 1 < text.length && text[i] == ChatColor.COLOR_CHAR) {
            val code = text[i + 1].lowercaseChar()
            when (code) {
                in '0'..'9', in 'a'..'f' -> {
                    // drop previous colors
                }

                'k', 'l', 'm', 'n', 'o' -> {
                    formats.append(ChatColor.COLOR_CHAR).append(code)
                }

                'r' -> {
                    // drop reset
                }

                else -> {
                    // unknown code: keep it
                    formats.append(ChatColor.COLOR_CHAR).append(code)
                }
            }
            i += 2
        }

        return color.toString() + formats + text.substring(i)
    }

    /**
     * Cuts a string by *visible* length (ignoring \u00A7 color codes).
     */
    private fun String.limitVisible(maxVisible: Int): String {
        var visible = 0
        val sb = StringBuilder()
        var i = 0
        while (i < this.length) {
            val c = this[i]
            if (c == ChatColor.COLOR_CHAR && i + 1 < this.length) {
                // keep color code
                sb.append(c).append(this[i + 1])
                i += 2
                continue
            }
            if (visible >= maxVisible) break
            sb.append(c)
            visible++
            i++
        }
        if (i < this.length) sb.append("…")
        return sb.toString()
    }
}
