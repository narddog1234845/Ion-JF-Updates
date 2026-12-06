package net.horizonsend.ion.server.miscellaneous.utils

import net.milkbowl.vault.economy.Economy
import org.bukkit.Bukkit
import org.bukkit.OfflinePlayer

/** Vault is optional on servers without an economy. Look up the current provider on demand. */
fun findVaultEconomy(): Economy? {
	if (!Bukkit.getPluginManager().isPluginEnabled("Vault")) return null
	return Bukkit.getServicesManager().getRegistration(Economy::class.java)?.provider?.takeIf { it.isEnabled }
}

/** Keeps Vault API types out of Bukkit's reflective listener registration. */
internal class VaultPayments(private val economy: Economy) {
	fun has(player: OfflinePlayer, amount: Double): Boolean = economy.has(player, amount)
	fun withdraw(player: OfflinePlayer, amount: Double): Boolean = economy.withdrawPlayer(player, amount).transactionSuccess()
	fun deposit(player: OfflinePlayer, amount: Double): Boolean = economy.depositPlayer(player, amount).transactionSuccess()
}

internal fun findVaultPayments(): VaultPayments? = findVaultEconomy()?.let(::VaultPayments)

val VAULT_ECO: Economy get() = checkNotNull(findVaultEconomy()) { "No enabled Vault economy provider is registered." }

fun OfflinePlayer.getMoneyBalance(): Double = VAULT_ECO.getBalance(this)

fun OfflinePlayer.hasEnoughMoney(amount: Number): Boolean = VAULT_ECO.has(this, amount.toDouble())

fun OfflinePlayer.depositMoney(amount: Number) = VAULT_ECO.depositPlayer(this, amount.toDouble())

fun OfflinePlayer.withdrawMoney(amount: Number) = VAULT_ECO.withdrawPlayer(this, amount.toDouble())
