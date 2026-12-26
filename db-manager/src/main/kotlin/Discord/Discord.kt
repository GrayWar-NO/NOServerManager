package com.graywar.noServerManager.dbManager.Discord

import com.graywar.noServerManager.dbManager.DB
import com.graywar.noServerManager.dbManager.EdgeAgentServiceImpl
import com.graywar.noServerManager.proto.*
import dev.kord.common.entity.Snowflake
import dev.kord.gateway.Intent
import dev.kord.gateway.PrivilegedIntent
import dev.kordex.core.builders.ExtensibleBotBuilder
import io.ktor.client.*
import io.ktor.client.plugins.*
import kotlinx.coroutines.*
import org.apache.logging.log4j.LogManager
import kotlin.time.Duration.Companion.seconds

data class ServerConfig(val publicChat: String, val privateChat: String)
data class LogFormat(val format: String, val sanitizeForCode: Boolean, val sanitizeForDiscord: Boolean)
data class OnOffFormat(
    val onFormat: String, val offFormat: String, val sanitizeForCode: Boolean, val sanitizeForDiscord: Boolean
)

data class OnOffEventFormat(val publicFormat: OnOffFormat, val privateFormat: OnOffFormat)
data class LogEventFormat(val publicFormat: LogFormat, val privateFormat: LogFormat)
data class ChatMessageFormatConfig(
    val chatMessageFormat: LogEventFormat,
    val missionChangeFormat: OnOffEventFormat,
    val joinLeaveFormat: OnOffEventFormat,
)

data class StatusConfig(
    val channel: ULong,
    val statusTimeoutSeconds: Int = 300,
    val updateRateSeconds: Int = 60,
    val excludedServers: List<Int>? = null,
    val serverOrder: List<Int>? = null
)


data class DiscordConfig(
    val enable: Boolean,
    val token: String,
    val guildID: ULong,
    val status: StatusConfig,
    val serverWebhooks: List<ServerConfig>,
    val chatMessages: ChatMessageFormatConfig,
    val teamKillWebhook: String,
    val teamKillFormat: LogFormat,
    val reportFormat: LogFormat,
    val banWebhook: String,
    val moderatorRole: ULong,
    val adminRole: ULong,
    val linkedRole: ULong
)

@OptIn(PrivilegedIntent::class)
class Discord(
    val config: DiscordConfig,
    val db: DB,
    val cbEdgeAgent: EdgeAgentServiceImpl,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
) {
    private val logger = LogManager.getLogger()

    private var botJob: Job? = null
    private lateinit var serverMessageExtensions: List<ChatMessagesExtension>
    internal lateinit var teamKillExt: TeamKillExtension
    internal lateinit var linkExt: LinkMeExtension
    internal lateinit var modListExt: ModListExtension
    internal lateinit var banWebhookExt: BanLogExt

    private val adminRole = Snowflake(config.adminRole)
    private val moderatorRole = Snowflake(config.moderatorRole)


    suspend fun start() {
        val guildID = Snowflake(config.guildID)

        val bot = ExtensibleBotBuilder().apply {
            kord {
                intents {
                    +Intent.GuildMessages
                    +Intent.MessageContent
                }
                httpClient = HttpClient {
                    install(HttpRequestRetry) {
                        maxRetries = 5
                        retryOnServerErrors(maxRetries = 5)
                        exponentialDelay()
                        retryIf { _, response ->
                            response.status.value == 503
                        }
                    }
                }
            }
            extensions {
                config.serverWebhooks.forEachIndexed { index, serverConfig ->
                    add {
                        ChatMessagesExtension(index, serverConfig, config.chatMessages, db) { username, content ->
                            cbEdgeAgent.discordMessageFlows[index + 1]?.trySend(
                                ChatBack.newBuilder().setSenderName(username).setMessage(content).build()
                            )
                        }
                    }
                }
                add {
                    TeamKillExtension(
                        config.teamKillWebhook,
                        config.teamKillFormat,
                        config.reportFormat,
                        moderatorRole
                    )
                }
                add { CentralServerExtension(db, cbEdgeAgent, adminRole, moderatorRole) }
                add { ModQueriesExtension(db, adminRole, moderatorRole) }
                add { LinkMeExtension(db, Snowflake(config.linkedRole), guildID) }
                add { StatsExtension(db) }
                add { Status(config.status, guildID, cbEdgeAgent, db.getAllServers()) }
                add { ModListExtension(guildID, moderatorRole, adminRole, db) }
                add { BanLogExt(config.banWebhook, db) }
            }
            hooks {
                afterExtensionsAdded {
                    serverMessageExtensions = List(config.serverWebhooks.size) { i ->
                        extensions["batch-chat-messages-$i"]!! as ChatMessagesExtension
                    }
                    linkExt = findExtension<LinkMeExtension>()!!
                    teamKillExt = findExtension<TeamKillExtension>()!!
                    banWebhookExt = findExtension<BanLogExt>()!!
                    modListExt = findExtension<ModListExtension>()!!
                }
            }
        }.build(config.token)

        botJob = scope.launch(CoroutineName("Kordex-Bot-Main")) {
            while (isActive) {
                try {
                    bot.start()
                } catch (e: Exception) {
                    logger.error("[Discord] Bot crashed", e)
                }
                logger.info("[Discord] Bot stopped. Restarting in 5s...")
                delay(5.seconds)
            }
        }
    }

    fun stop() {
        botJob?.cancel()
    }

    suspend fun sendCallbackEvent(message: CallbackEvent) {
        when (message) {
            is CallbackEvent.BanEvent -> banWebhookExt.log(message.event, message.source)
            is CallbackEvent.LinkEvent -> linkExt.newLink(message.event)
            is CallbackEvent.ReportEvent -> teamKillExt.sendReport(message.event, message.source)
            is CallbackEvent.ServerEvent -> sendLoggedEvent(message.event, message.serverID)
            is CallbackEvent.TeamKillEvent -> teamKillExt.sendTeamKill(
                message.event.first, message.event.second, message.event.third, message.source
            )
        }
    }

    suspend fun sendLoggedEvent(message: LoggedServerEvent, server: Int) {
        serverMessageExtensions[server - 1].sendEvent(message)
    }

}

sealed interface CallbackEvent {
    data class ServerEvent(val event: LoggedServerEvent, val serverID: Int) : CallbackEvent
    data class TeamKillEvent(val event: Triple<KillLog, String, String>, val source: String) : CallbackEvent
    data class LinkEvent(val event: LinkUser) : CallbackEvent
    data class ReportEvent(val event: ServerReport, val source: String) : CallbackEvent
    data class BanEvent(val event: BanRequest, val source: String) : CallbackEvent
}

sealed interface LoggedServerEvent {
    data class ChatEvent(val event: ChatLog) : LoggedServerEvent
    data class MissionEvent(val event: MissionStatus) : LoggedServerEvent
    data class PlayerEvent(val event: JoinLeaveLog) : LoggedServerEvent
    data class KickEvent(val event: KickLog) : LoggedServerEvent
}


fun escapeDiscordMarkdown(text: String): String =
    text.replace(Regex("""([\\*_~`|#\[])"""), """\\$1""").replace(Regex(""":?//"""), "$0\u200B")

fun escapeForCodeBlock(text: String) = text.replace("```", "``\u200B`")
