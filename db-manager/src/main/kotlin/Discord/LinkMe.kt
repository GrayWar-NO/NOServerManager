package com.graywar.noServerManager.dbManager.Discord

import com.graywar.noServerManager.dbManager.DB
import com.graywar.noServerManager.proto.LinkUser
import dev.kord.common.entity.Snowflake
import dev.kord.core.exception.EntityNotFoundException
import dev.kordex.core.checks.userFor
import dev.kordex.core.commands.Arguments
import dev.kordex.core.commands.converters.impl.int
import dev.kordex.core.extensions.Extension
import dev.kordex.core.extensions.ephemeralSlashCommand
import dev.kordex.i18n.Key
import io.ktor.utils.io.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.apache.logging.log4j.LogManager
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds


class LinkMeExtension(val db: DB, val linkedRole: Snowflake, val linkedGuild: Snowflake) : Extension() {
    private val logger = LogManager.getLogger(LinkMeExtension::class.java)

    override val name: String = "linkMe"
    val codesToSteamIDs = mutableMapOf<Int, ULong>()

    class LinkMeArguments : Arguments() {
        val code by int {
            name = Key("code")
            description = Key("code you got in the game")
        }
    }

    override suspend fun setup() {
        ephemeralSlashCommand(::LinkMeArguments) {
            name = Key("linkme")
            description = Key("Links your discord to your in-game stats. Use /linkme in-game first!")

            check {
                val user = userFor(event)
                if (user == null) {
                    fail(Key("User not found."))
                    return@check
                }
                if (db.isUserInDb(user.id.toString())) {
                    fail(Key("Your discord was already linked. You cannot do it again."))
                    return@check
                }
                pass()
            }

            action {
                val steamID = codesToSteamIDs[arguments.code]
                if (steamID == null) {
                    respond {
                        content = "the code ${arguments.code} you have given was not registered. Use /linkme in-game first!"
                    }
                    return@action
                }
                db.addLink(steamID, user.id.toString())
                addLinkedRole(user.id)
                codesToSteamIDs.remove(arguments.code)
                respond {
                    content = "Your in-game stats have been linked successfully!"
                }
            }
        }
        CoroutineScope(Dispatchers.Default + CoroutineName("Role initializer")).launch {
            initLinkedRoles()
        }
    }

    fun newLink(link: LinkUser) {
        codesToSteamIDs[link.oneTimeCode] = link.senderSteamID.toULong()
        kord.launch {
            delay(10.minutes)
            if (codesToSteamIDs.keys.contains(link.oneTimeCode)) {
                codesToSteamIDs.remove(link.oneTimeCode)
            }
        }
    }

    suspend fun addLinkedRole(userId: Snowflake) {
        try {
            val guild = kord.getGuild(linkedGuild)
            val member = guild.getMember(userId)
            member.addRole(linkedRole)
        } catch (_: EntityNotFoundException) {
            logger.warn("Could not add linked role to user {}", userId.value)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    suspend fun initLinkedRoles() {
        db.getLinkedUsers().chunked(5).forEach { batch ->
            batch.forEach { user -> addLinkedRole(Snowflake(user)) }
            delay(1.seconds)
        }
        logger.info("Finished initializing discord roles")
    }

}
