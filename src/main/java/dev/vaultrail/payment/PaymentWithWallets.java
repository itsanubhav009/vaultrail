package dev.vaultrail.payment;

import dev.vaultrail.wallet.Wallet;

record PaymentWithWallets(Payment payment, Wallet payer, Wallet payee) {}
