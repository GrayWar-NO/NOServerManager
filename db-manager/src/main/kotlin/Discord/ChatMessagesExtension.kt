package com.graywar.noServerManager.dbManager.Discord

import com.graywar.noServerManager.dbManager.DB
import com.graywar.noServerManager.proto.ChatBack
import com.graywar.noServerManager.proto.ChatLog
import com.graywar.noServerManager.proto.JoinLeaveLog
import com.graywar.noServerManager.proto.KickLog
import com.graywar.noServerManager.proto.MissionStatus
import dev.kord.core.event.Event
import dev.kord.core.event.message.MessageCreateEvent
import dev.kordex.core.extensions.Extension
import dev.kordex.core.extensions.event
import kotlinx.coroutines.channels.SendChannel

class ChatMessagesExtension(
    val serverConfigs: List<ServerConfig>,
    val formatConfig: ChatMessageFormatConfig,
    val discordMessageFlows: Map<Int, SendChannel<ChatBack>>,
    val db: DB,
) : Extension() {
    override val name: String = "batch-chat-messages"

    private lateinit var publicMessageWebhooks: List<WebhookSender>
    private lateinit var privateMessageWebhooks: List<WebhookSender>

    suspend fun sendEvent(index: Int, message: LoggedServerEvent) {
        val i = index - 1
        when (message) {
            is LoggedServerEvent.KickEvent -> sendKick(i, message.event)
            is LoggedServerEvent.ChatEvent -> sendChatMessage(i, message.event)
            is LoggedServerEvent.MissionEvent -> sendMissionChange(i, message.event)
            is LoggedServerEvent.PlayerEvent -> sendPlayerJoinLeave(i, message.event)
        }
    }

    private suspend fun sendChatMessage(i: Int, message: ChatLog) {
        val config = formatConfig.chatMessageFormat
        val steamID = message.senderSteamID.toULong()
        val userName = db.getLastPlayerName(steamID)

        val private = TemplateString(config.privateFormat)
        val public = TemplateString(config.publicFormat)
        val argMap = mapOf(
            "message" to message.message,
            "channel" to message.messageChannel,
            "userName" to userName,
            "steamID" to steamID.toString(),
        )

        privateMessageWebhooks[i].send(
            username = "$userName in ${message.messageChannel} chat",
            content = private.format(argMap)
        )
        if (message.messageChannel == "all") {
            publicMessageWebhooks[i].send(
                username = userName,
                content = public.format(argMap)
            )
        }
    }

    private suspend fun sendKick(i: Int, message: KickLog) {
        val steamID = message.steamID.toULong()
        privateMessageWebhooks[i].send("${db.getLastPlayerName(steamID)}(${steamID}) got kicked for ${message.reason}")
    }

    private suspend fun sendPlayerJoinLeave(i: Int, message: JoinLeaveLog) {
        val config = formatConfig.joinLeaveFormat
        val public = TemplateString(
            LogFormat(
                if (message.isOn) config.publicFormat.onFormat else config.publicFormat.offFormat,
                config.publicFormat.sanitizeForCode,
                config.publicFormat.sanitizeForDiscord
            )
        )

        val private = TemplateString(
            LogFormat(
                if (message.isOn) config.privateFormat.onFormat else config.privateFormat.offFormat,
                config.privateFormat.sanitizeForCode,
                config.privateFormat.sanitizeForDiscord
            )
        )

        val argMap = mutableMapOf(
            "name" to message.name,
            "steamID" to message.steamID.toString(),
        )

        if (message.hasScore()) {
            argMap["score"] = message.score.toString()
        }

        privateMessageWebhooks[i].send(private.format(argMap))
        publicMessageWebhooks[i].send(public.format(argMap))
    }

    private suspend fun sendMissionChange(i: Int, message: MissionStatus) {
        val config = formatConfig.missionChangeFormat
        val public = TemplateString(
            LogFormat(
                if (message.hasMissionName()) config.publicFormat.onFormat else config.publicFormat.offFormat,
                config.publicFormat.sanitizeForCode,
                config.publicFormat.sanitizeForDiscord
            )
        )

        val private = TemplateString(
            LogFormat(
                if (message.hasMissionName()) config.privateFormat.onFormat else config.privateFormat.offFormat,
                config.privateFormat.sanitizeForCode,
                config.privateFormat.sanitizeForDiscord
            )
        )

        val argMap = if (message.hasMissionName()) mapOf("missionName" to message.missionName) else emptyMap()

        privateMessageWebhooks[i].send(private.format(argMap))
        publicMessageWebhooks[i].send(public.format(argMap))
    }

    override suspend fun setup() {
        publicMessageWebhooks =
            serverConfigs.map { WebhookSender(kord, it.publicChat, "Message forwarder") }
        privateMessageWebhooks = serverConfigs.map {
            WebhookSender(kord, it.privateChat, "Message forwarder")
        }

        val channelIds = publicMessageWebhooks.map { it.webhook.channelId }

        event<MessageCreateEvent> {
            check {
                if (!(event.message.author?.isBot ?: true) &&
                    event.member != null &&
                    channelIds.contains(event.message.channelId)
                ) pass() else fail()
            }
            action {
                discordMessageFlows[channelIds.indexOf(event.message.channelId)]?.trySend(
                    ChatBack.newBuilder().setSenderName(event.member!!.effectiveName).setMessage(event.message.content)
                        .build()
                )
            }
        }

        println("BREAKPOINT HERE")
    }
}
