package com.mcdiamondfire.verifybot

import com.mcdiamondfire.verifybot.db.DATABASE
import com.mcdiamondfire.verifybot.db.LinkedAccounts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.*
import net.dv8tion.jda.api.JDABuilder
import net.dv8tion.jda.api.events.GenericEvent
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent
import net.dv8tion.jda.api.interactions.components.Modal
import net.dv8tion.jda.api.interactions.components.text.TextInput
import net.dv8tion.jda.api.interactions.components.text.TextInputStyle
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.neq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.select
import org.jetbrains.exposed.sql.transactions.experimental.suspendedTransactionAsync
import org.jetbrains.exposed.sql.update
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

val LOG = LoggerFactory.getLogger("VerifyBot")

private val CODE_PATTERN = Regex("[A-Za-z0-9]{1,32}")

fun main() {
	val scope = CoroutineScope(Dispatchers.Default + SupervisorJob() + CoroutineExceptionHandler { ctx, throwable ->
		LOG.error("Exception thrown in coroutine: $ctx", throwable)
	})

	val events = MutableSharedFlow<GenericEvent>()

	JDABuilder.createLight(Config.token)
		.setEventManager(FlowEventManager(scope, events))
		.build()

	events.filterIsInstance<ButtonInteractionEvent>()
		.filter { it.componentId == "open_verify_prompt" }
		.onEach { event -> guard("verify button from ${event.user.id}") { openVerifyModal(event) } }
		.restartOnFailure("Button")
		.launchIn(scope)

	events.filterIsInstance<ModalInteractionEvent>()
		.filter { it.modalId == "verify_modal" }
		.onEach { event ->
			guard("verify modal from ${event.user.id}", { event.respond("$ERR Something went wrong, please try again later.") }) {
				handleVerifySubmission(event)
			}
		}
		.restartOnFailure("Modal")
		.launchIn(scope)
}

private fun openVerifyModal(event: ButtonInteractionEvent) {
	LOG.info("Opened verify modal for ${event.user.asTag} ${event.user.id}")

	event.replyModal(
		Modal.create("verify_modal", "Enter Your Information")
			.addActionRow(
				TextInput.create("username", "Minecraft Username", TextInputStyle.SHORT)
					.setMinLength(3)
					.setMaxLength(16)
					.build()
			)
			.addActionRow(
				TextInput.create("secret_key", "Verification Code", TextInputStyle.SHORT)
					.setPlaceholder("Type /verify on mcdiamondfire.com to get a code...")
					.setMaxLength(20)
					.build()
			)

			.build()
	).queue()
}

private suspend fun handleVerifySubmission(event: ModalInteractionEvent) {
	val username = event.values.find { it.id == "username" }?.asString?.trim().orEmpty()
	val key = event.values.find { it.id == "secret_key" }?.asString?.trim().orEmpty()
		.removePrefix("#") // Trim off leading #
		.trim()

	LOG.info("Attempting to verify ${event.user.asTag} ${event.user.id} with $username/$key...")

	event.deferReply(true).queue()

	if (!CODE_PATTERN.matches(key)) {
		LOG.warn("Rejected malformed verification code (${key.length} chars).")
		return event.respond("$ERR That doesn't look like a verification code. Type /verify on mcdiamondfire.com to get one.")
	}

	val verifiedRole = event.guild?.getRoleById(Config.verifiedRole) ?: return event.respond("$ERR Internal error")

	val result = suspendedTransactionAsync(db = DATABASE) {
		val res = LinkedAccounts.select(LinkedAccounts.secretKey eq key).singleOrNull()
			?: return@suspendedTransactionAsync VerifyResult.NoAccount

		val name = res[LinkedAccounts.playerName]
		val uuid = res[LinkedAccounts.playerUuid]

		if (!name.equals(username, true)) {
			return@suspendedTransactionAsync VerifyResult.UsernameMismatch
		}

		// A Discord account links to one player, so drop any account it was linked to before
		LinkedAccounts.update({ (LinkedAccounts.discordId eq event.user.id) and (LinkedAccounts.playerUuid neq uuid) }) {
			it[discordId] = null
		}

		// Remove the key, set the Discord id
		LinkedAccounts.update({ LinkedAccounts.playerUuid eq uuid }) {
			it[secretKey] = null
			it[discordId] = event.user.id
		}

		VerifyResult.Verified(name, uuid.value)
	}.await()

	when (result) {
		VerifyResult.NoAccount -> {
			LOG.warn("User had no associated account.")
			event.respond("$ERR There is no account associated with this code.")
		}

		VerifyResult.UsernameMismatch -> {
			LOG.warn("User entered correct code, but incorrect username.")
			event.respond("$ERR Your username did not match that associated with the code.")
		}

		is VerifyResult.Verified -> {
			LOG.info("Username and code matched! Verifying as ${result.name}/${result.uuid}")
			LOG.info("Database updated.")

			event.hook.sendMessage("$OK Your account has been successfully verified!")
				.setEphemeral(true)

				.delay(5, TimeUnit.SECONDS)
				.and(event.guild!!.addRoleToMember(event.user, verifiedRole)) // Add the role
				.and(event.member!!.modifyNickname(result.name)) // Set their nickname

				.queue(null) { LOG.error("Failed to apply role/nickname for ${event.user.id}", it) }
		}
	}
}

private sealed interface VerifyResult {
	object NoAccount : VerifyResult
	object UsernameMismatch : VerifyResult
	data class Verified(val name: String, val uuid: String) : VerifyResult
}

private fun ModalInteractionEvent.respond(message: String) =
	hook.sendMessage(message).setEphemeral(true).queue()

private suspend fun guard(what: String, onFailure: () -> Unit = {}, block: suspend () -> Unit) {
	try {
		// Own scope, so a failed transaction cancels only this event and not the listener
		coroutineScope { block() }
	} catch (e: CancellationException) {
		throw e
	} catch (t: Throwable) {
		LOG.error("Failed handling $what", t)
		onFailure()
	}
}

private fun <T> Flow<T>.restartOnFailure(name: String): Flow<T> = retry { cause ->
	if (cause is CancellationException) return@retry false

	LOG.error("$name listener died unexpectedly, restarting it", cause)
	true
}
