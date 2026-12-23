package com.bilt.pos.emulator

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import com.bilt.pos.emulator.catalog.CustomItem
import com.bilt.pos.emulator.catalog.MockProductProvider
import com.bilt.pos.emulator.catalog.Product
import com.bilt.pos.emulator.session.BasketLine
import com.bilt.pos.emulator.session.CardPaymentUi
import com.bilt.pos.emulator.session.ConnectionPhase
import com.bilt.pos.emulator.session.ConnectionStatus
import com.bilt.pos.emulator.session.EmulatorController
import com.bilt.pos.emulator.session.EmulatorState
import com.bilt.pos.emulator.session.LabeledReceipt
import com.bilt.pos.emulator.session.LoyaltyOptions
import com.bilt.pos.emulator.session.MemberIdentity
import com.bilt.pos.emulator.session.MemberLookupKind
import com.bilt.pos.emulator.session.MemberRewardKind
import com.bilt.pos.emulator.session.MemberRewardUi
import com.bilt.pos.emulator.session.PartialApprovalAction
import com.bilt.pos.emulator.session.PartialApprovalPrompt
import com.bilt.pos.emulator.session.PaymentOutcome
import com.bilt.pos.emulator.session.PaymentRecoveryAction
import com.bilt.pos.emulator.session.PaymentRecoveryPrompt
import com.bilt.pos.emulator.session.SaleItemUi
import com.bilt.pos.emulator.session.StoredSaleUi
import com.bilt.pos.emulator.session.StoredValueOptions
import com.bilt.pos.emulator.session.TlsStatus
import com.bilt.pos.emulator.session.VasServiceUi
import com.bilt.pos.emulator.session.VasUi
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.skia.EncodedImageFormat

/**
 * Renders the full emulator UI headlessly ([ImageComposeScene], no window or display needed) in two
 * representative states — a render smoke test that doubles as the screenshot generator: the PNGs
 * land in `build/screenshots`, and the copies committed under `emulator/docs` are refreshed from
 * there when the UI changes.
 */
class ScreenshotGenerator {

    private class FakeController(state: EmulatorState) : EmulatorController {
        override val state: StateFlow<EmulatorState> = MutableStateFlow(state)

        override fun autodetectAddress() = Unit

        override fun connect(
            address: String,
            encryptionEnabled: Boolean,
            passphraseOverride: String?,
            adbTunnel: Boolean,
        ) = Unit

        override fun disconnect() = Unit

        override fun startSession() = Unit

        override fun endSession() = Unit

        override fun addProduct(product: Product) = Unit

        override fun addCustomItem(priceMinor: Long) = true

        override fun updateCustomItemPrice(sku: String, priceMinor: Long) = true

        override fun removeCustomItem(sku: String) = true

        override fun addGiftCardPurchase(amount: String, cardNumber: String) = Unit

        override fun inquireStoredValueBalance(cardNumber: String) = Unit

        override fun activateStoredValue(cardNumber: String) = Unit

        override fun applyCredit(itemId: String, amount: String, label: String) = Unit

        override fun applyDiscount(itemId: String, amount: String, label: String) = Unit

        override fun settle(
            loyalty: LoyaltyOptions,
            storedValue: StoredValueOptions?,
            net: Boolean,
            cardPayments: List<String>,
            partialApprovals: Boolean,
            autoChargeRemainder: Boolean,
        ) = Unit

        override fun identifyMember() = Unit

        override fun identifyMemberBy(kind: MemberLookupKind, value: String) = Unit

        override fun acquireCard() = Unit

        override fun refundSale(saleId: String) = Unit

        override fun addReturnToBasket(
            saleId: String,
            skus: Set<String>,
            cardPoiTransactionId: String?,
        ) = Unit

        override fun clearBasket() = Unit

        override fun abort() = Unit

        override fun dismissPaymentOutcome() = Unit
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun render(
        state: EmulatorState,
        file: File,
        initialTab: EmulatorTab = EmulatorTab.SALE,
        initialSalePane: SaleTabPane = SaleTabPane.PRODUCTS,
        widthDp: Int = 1500,
        heightDp: Int = 1000,
        splitCard: SplitCardSeed? = null,
    ) {
        // the default 1500x1000 dp at 2x density is the desktop window's
        // default size, above the side-log breakpoint so the log column renders
        val scene =
            ImageComposeScene(width = widthDp * 2, height = heightDp * 2, density = Density(2f)) {
                CompositionLocalProvider(LocalSplitCardSeed provides splitCard) {
                    EmulatorApp(
                        FakeController(state),
                        MockProductProvider.products(),
                        initialTab,
                        initialSalePane,
                    )
                }
            }
        repeat(3) { scene.render(it * 1_000_000_000L) }
        val png = scene.render(3_000_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes
        scene.close()
        // the render itself is the test: a composition crash or an empty
        // frame fails here, screenshots are the byproduct
        assertTrue(png.size > 10_000, "suspiciously small render: ${png.size} bytes")
        file.writeBytes(png)
        println("wrote ${file.absolutePath}")
    }

    @Test
    fun generate() {
        // test JVM user.dir is the module directory
        val dir = File("build/screenshots").apply { mkdirs() }.absolutePath
        val midCheckout =
            EmulatorState(
                terminalAddress = "192.168.1.57",
                connection = ConnectionStatus(ConnectionPhase.CONNECTED, "POI OK"),
                tls = TlsStatus.Verified,
                encryptionEnabled = true,
                sessionId = "3f9c2a7e-5d41-4b8a-9c16-8e2f70d1b634",
                basket =
                    listOf(
                        BasketLine("SKU-014", "Wireless Earbuds", 1, "129.99"),
                        BasketLine("SKU-003", "Sparkling Water 12-pack", 2, "13.98"),
                        BasketLine("SKU-021", "Desk Lamp", 1, "34.99"),
                    ),
                basketTotal = "189.89",
                basketTax = "10.93",
                // the prompted sign-in reports no balance of its own — the
                // shopper context's points balance is what the card shows
                member =
                    MemberIdentity.Found(
                        memberId = "98234",
                        loyaltyBrand = "WALLET_VAS_LOYALTY",
                        pointBalance = 42000,
                        name = "Aloy Pelta",
                        tierName = "Gold",
                        rewards =
                            listOf(
                                MemberRewardUi(
                                    rewardRef = "rwd:RWD-44021",
                                    kind = MemberRewardKind.REWARD,
                                    description = "$10 Off Purchase",
                                    expiresAtLabel = "Sep 30, 2025",
                                )
                            ),
                    ),
                events =
                    listOf(
                        "10:41:03 Connecting to https://192.168.1.57:8443/nexo (encryption=true)",
                        "10:41:04 TLS: verified",
                        "10:41:04 Terminal connected (POI status: OK)",
                        "10:41:12 Checkout session started (id 3f9c2a7e)",
                        "10:41:12 Customer display refreshed",
                        "10:41:20 Added Wireless Earbuds ($129.99)",
                        "10:41:24 Added Sparkling Water 12-pack ($6.99)",
                        "10:41:25 Added Sparkling Water 12-pack ($6.99)",
                        "10:41:31 Added Desk Lamp ($34.99)",
                        "10:41:34 Loyalty sign-in on the terminal…",
                        "10:41:38 Member identified: 98234 · WALLET_VAS_LOYALTY, 42000 pts, 1 reward(s)",
                    ),
            )
        render(midCheckout, File(dir, "emulator-mid-checkout.png"))
        // the member card's slot stays empty on a guest checkout
        render(midCheckout.copy(member = null), File(dir, "emulator-no-member.png"))
        render(
            midCheckout.copy(
                paymentInProgress = true,
                paymentRecovery =
                    PaymentRecoveryPrompt(
                        "Step: CARD_CHARGE\nDECLINED: Payment refused\nAmount due: USD 189.89",
                        listOf(
                            PaymentRecoveryAction.RETRY,
                            PaymentRecoveryAction.CASH,
                            PaymentRecoveryAction.ABORT,
                            PaymentRecoveryAction.ABANDON,
                        ),
                        {},
                    ),
            ),
            File(dir, "emulator-payment-recovery.png"),
        )

        // a wallet read with several passes and an unparsed report: the
        // card caps and scrolls these lines, so check they wrap and clip
        // both on the wide layout and on a compact viewport
        val found = midCheckout.member as MemberIdentity.Found
        val walletRead =
            midCheckout.copy(
                member =
                    found.copy(
                        vas =
                            VasUi(
                                source = "Apple Wallet",
                                merchantId = "pass.com.bilt.rewards",
                                services =
                                    listOf(
                                        VasServiceUi(
                                            "bilt-rewards",
                                            "LOYALTY",
                                            "SUCCESS",
                                            "A1B2C3D4E5F60718293A4B5C6D7E8F90",
                                            "1760000000",
                                        ),
                                        VasServiceUi(
                                            "bilt-offers",
                                            "OFFER",
                                            "SUCCESS",
                                            "0A1B2C3D",
                                            null,
                                        ),
                                        VasServiceUi(null, null, "DATA_NOT_FOUND", null, null),
                                    ),
                                raw = "9F2A0100" + "AB12CD34".repeat(40),
                            )
                    )
            )
        render(walletRead, File(dir, "emulator-wallet-vas.png"))
        render(
            walletRead,
            File(dir, "emulator-wallet-vas-compact.png"),
            widthDp = 420,
            heightDp = 1300,
        )

        val keypad =
            midCheckout.copy(
                basket =
                    midCheckout.basket +
                        BasketLine(
                            sku = "${CustomItem.SKU_PREFIX}1",
                            description = CustomItem.DESCRIPTION,
                            quantity = 1,
                            lineTotal = "24.00",
                            editablePriceMinor = 2400,
                        ),
                basketTotal = "213.89",
                events =
                    midCheckout.events +
                        "10:41:35 Added custom amount $24.00 (${CustomItem.SKU_PREFIX}1)",
            )
        render(keypad, File(dir, "emulator-keypad.png"), initialSalePane = SaleTabPane.KEYPAD)

        val paid =
            midCheckout.copy(
                // a fully collected payment ends the checkout automatically,
                // clearing the basket; the summary line carries the outcome
                sessionId = null,
                basket = emptyList(),
                basketTotal = "0.00",
                basketTax = "0.00",
                // and the member with it — they belong to that checkout
                member = null,
                lastPayment =
                    "Settled $174.89 — card $169.89 (Visa), rebates −$10.00, " +
                        "5 pts −$5.00, earned 175 pts (balance 964)",
                events =
                    midCheckout.events +
                        listOf(
                            "10:41:48 Starting settlement — rebates on, redemption on, award on",
                            "10:41:50 Rebates applied: −$10.00 → total $179.89",
                            "10:41:51 Points redeemed: 5 (−$5.00) → total $174.89",
                            "10:42:03 Settled $174.89 — card $169.89 (Visa), rebates −$10.00, " +
                                "5 pts −$5.00, earned 175 pts (balance 964)",
                            "10:42:03 Settlement complete — ending the checkout automatically",
                            "10:42:04 Checkout ended",
                        ),
            )
        render(paid, File(dir, "emulator-paid.png"))

        val refund =
            paid.copy(
                sales =
                    listOf(
                        StoredSaleUi(
                            id = "9d1f4c2b-7a53-4e08-b1d9-2c6e91f0a487",
                            completedAtLabel = "Aug 6, 10:42",
                            totalAmount = "174.89",
                            memberId = "98234",
                            items =
                                listOf(
                                    SaleItemUi("SKU-014", "Wireless Earbuds", 1, 12999),
                                    SaleItemUi("SKU-003", "Sparkling Water 12-pack", 2, 1398),
                                    SaleItemUi("SKU-021", "Desk Lamp", 1, 3499),
                                ),
                        ),
                        StoredSaleUi(
                            id = "5b8e03d6-1f27-49c4-a8f2-70b3c9e514d2",
                            completedAtLabel = "Aug 6, 09:58",
                            totalAmount = "42.50",
                            items = listOf(SaleItemUi("SKU-007", "Coffee Beans 1kg", 1, 4250)),
                            refunded = true,
                            fullyRefunded = true,
                        ),
                        StoredSaleUi(
                            id = "e2c76a91-3d40-4b6f-95c8-1a09d4f7b325",
                            completedAtLabel = "Aug 5, 17:21",
                            totalAmount = "89.99",
                            voided = true,
                        ),
                    )
            )
        render(refund, File(dir, "emulator-refund.png"), initialTab = EmulatorTab.REFUND)

        // split card: two planned amounts typed in, the remainder on a third card
        render(
            midCheckout,
            File(dir, "emulator-split-card.png"),
            heightDp = 1250,
            splitCard = SplitCardSeed(listOf("60.00", "50.00")),
        )

        // a card approved $60.00 of $100.00 on a sale with no planned payment left
        val partialPrompt =
            PartialApprovalPrompt(
                approved = "60.00",
                requested = "100.00",
                shortfall = "40.00",
                amountDue = "40.00",
                actions =
                    listOf(
                        PartialApprovalAction.ANOTHER_CARD,
                        PartialApprovalAction.CASH,
                        PartialApprovalAction.CANCEL_SALE,
                    ),
                choose = {},
            )
        render(
            midCheckout.copy(paymentInProgress = true, partialApproval = partialPrompt),
            File(dir, "emulator-partial-approval.png"),
        )
        render(
            midCheckout.copy(
                paymentInProgress = true,
                partialApproval =
                    PartialApprovalPrompt(
                        approved = "12.00",
                        requested = "20.00",
                        shortfall = "8.00",
                        amountDue = "88.00",
                        actions = PartialApprovalAction.entries,
                        choose = {},
                    ),
            ),
            File(dir, "emulator-partial-approval-planned.png"),
        )

        // a settled split sale: a line and a receipt per card payment
        render(
            paid.copy(
                paymentOutcome =
                    PaymentOutcome(
                        success = true,
                        title = "Settlement complete",
                        message =
                            "Settled $100.00\n2 cards $60.00 + $40.00\n" +
                                "Card 1 $60.00 · Visa ····1111 · approval SIM-APPROVED · partial\n" +
                                "Card 2 $40.00 · Visa ····1111 · approval SIM-APPROVED",
                        receipts =
                            listOf(
                                LabeledReceipt(
                                    "Card 1 receipt",
                                    "BILT CAFE\nSALE            $60.00\nVISA ****1111\nAPPROVED (PARTIAL)",
                                ),
                                LabeledReceipt(
                                    "Card 2 receipt",
                                    "BILT CAFE\nSALE            $40.00\nVISA ****1111\nAPPROVED",
                                ),
                            ),
                    )
            ),
            File(dir, "emulator-split-outcome.png"),
        )

        // a split sale on the Refund tab, partly refunded so item returns are on offer
        val cards =
            listOf(
                CardPaymentUi(
                    "Card 1",
                    "60.00",
                    "poi-1",
                    "Visa",
                    "1111",
                    "SIM-APPROVED",
                    partial = true,
                    remainingAmount = "60.00",
                ),
                CardPaymentUi(
                    "Card 2",
                    "40.00",
                    "poi-2",
                    "Visa",
                    "4242",
                    "SIM-APPROVED",
                    remainingAmount = "40.00",
                ),
            )
        render(
            paid.copy(
                sessionId = "3f9c2a7e-5d41-4b8a-9c16-8e2f70d1b634",
                sales =
                    listOf(
                        StoredSaleUi(
                            id = "9d1f4c2b-7a53-4e08-b1d9-2c6e91f0a487",
                            completedAtLabel = "Aug 6, 10:42",
                            totalAmount = "100.00",
                            items =
                                listOf(
                                    SaleItemUi("SKU-014", "Wireless Earbuds", 1, 6000),
                                    SaleItemUi("SKU-021", "Desk Lamp", 1, 4000),
                                ),
                            refunded = true,
                            fullRefundAvailable = false,
                            cardPayments = cards,
                        )
                    ),
            ),
            File(dir, "emulator-split-refund.png"),
            initialTab = EmulatorTab.REFUND,
        )
    }
}
