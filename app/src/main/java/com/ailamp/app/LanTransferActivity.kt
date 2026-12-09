package com.ailamp.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.chaquo.python.Python
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class LanTransferActivity : AppCompatActivity() {
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val availability get() = (application as AiLampApplication).lanAvailability
    private var reachable = emptyMap<String, LanAgentTransfer.Peer>()
    private val lastAddresses = mutableMapOf<String, String>()
    private val missedProbes = mutableMapOf<String, Int>()
    private lateinit var screen: LinearLayout
    private lateinit var network: Button
    private lateinit var paired: LinearLayout
    private lateinit var offers: LinearLayout
    private lateinit var deviceHint: TextView
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var confirmation: TextView
    private lateinit var transferActions: LinearLayout
    private lateinit var transferActionsFallback: LinearLayout
    private val transferActionsByPeer = mutableMapOf<String, LinearLayout>()
    private lateinit var receive: Button
    private lateinit var send: Button
    private lateinit var cancel: Button
    private var selected: LanAgentTransfer.Peer? = null
    private var transfer: Job? = null
    private var activeTransferButton: Button? = null
    private var importing = false
    private var visible = false
    private var replacementSource: LanAgentTransfer.Peer? = null
    private var incomingOffers = emptyList<org.json.JSONObject>()
    private var pendingOffer: String? = null
    private val location = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        renderNetwork()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setResult(RESULT_CANCELED)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!importing) finish()
            }
        })
        screen = column().apply {
            val padding = (16 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(this).apply { setText(R.string.archive_lan_screen_title); textSize = 23f },
            LinearLayout.LayoutParams(0, -2, 1f))
        val closeSize = (48 * resources.displayMetrics.density + 0.5f).toInt()
        header.addView(ImageButton(this, null, 0, R.style.EditorAction).apply {
            setImageResource(R.drawable.ic_shell_back)
            contentDescription = getString(R.string.back_to_chat)
            setOnClickListener { if (!importing) finish() }
        }, LinearLayout.LayoutParams(closeSize, closeSize))
        screen.addView(header)
        network = button(R.string.archive_lan_state_starting, ::changeNetworkPermission).apply {
            isAllCaps = false
        }
        label(R.string.archive_lan_devices, heading = true)
        paired = column().also(screen::addView)
        offers = column().also(screen::addView)
        confirmation = label(R.string.archive_import_confirm).apply { visibility = View.GONE }
        receive = button(R.string.archive_lan_pull) {
            val source = replacementSource
            if (source != null) startTransfer(source, pendingOffer)
            else selected?.let { confirmReplacement(it) }
        }.apply { visibility = View.GONE }
        send = button(R.string.archive_lan_push) {
            selected?.let(::offerTransfer)
        }.apply { visibility = View.GONE }
        cancel = button(android.R.string.cancel) {
            transfer?.let { it.cancel(); return@button }
            val offerId = pendingOffer
            if (offerId == null) {
                clearConfirmation()
                renderNetwork()
            } else {
                rejectOffer(offerId)
            }
        }.apply { visibility = View.GONE }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }.also(screen::addView)
        transferActionsFallback = column().also(screen::addView)
        transferActions = column().apply {
            val inset = (12 * resources.displayMetrics.density).toInt()
            setPadding(inset, 0, inset, inset / 2)
        }.also(transferActionsFallback::addView)
        for (control in listOf(confirmation, receive, send, cancel, progress)) {
            screen.removeView(control)
            transferActions.addView(control)
        }
        styleTransferAction(receive)
        styleTransferAction(send)
        deviceHint = label(R.string.archive_lan_choose_device)
        status = TextView(this).also(screen::addView)
        setContentView(ScrollView(this).apply { addView(screen) })
        renderNetwork()
        scope.launch { availability.state.collect { renderNetwork() } }
        scope.launch { availability.paired.collect { renderPaired() } }
        scope.launch { availability.offers.collect(::renderOffers) }
        scope.launch { monitorAvailability() }
    }

    private suspend fun monitorAvailability() {
        var network: LanAgentTransfer.Wifi? = null
        var nextDiscovery = 0L
        while (kotlin.coroutines.coroutineContext.isActive) {
            val wifi = LanAgentTransfer.wifi(this)?.takeIf { LanAgentTransfer.isAllowed(this, it) }
            if (wifi != network) {
                network = wifi
                nextDiscovery = 0L
                lastAddresses.clear()
                missedProbes.clear()
                setReachable(emptyMap())
                renderNetwork()
            }
            val devices = (availability.paired.value + reachable.values).distinctBy { it.id }
            if (visible && wifi != null && transfer == null) {
                val ids = devices.map { it.id }.toSet()
                val addresses = devices.associate { it.id to (lastAddresses[it.id] ?: it.address) }
                val results = withContext(Dispatchers.IO) {
                    coroutineScope {
                        addresses.map { (id, address) ->
                            async { id to LanAgentTransfer.probe(wifi, address, timeout = 1200)?.takeIf { it.id == id } }
                        }.awaitAll()
                    }
                }
                if (visible && LanAgentTransfer.wifi(this) == wifi && LanAgentTransfer.isAllowed(this, wifi)) {
                    val updated = reachable.filterKeys { it in ids }.toMutableMap()
                    lastAddresses.keys.retainAll(ids)
                    missedProbes.keys.retainAll(ids)
                    for ((id, peer) in results) {
                        if (peer != null) {
                            lastAddresses[id] = peer.address
                            missedProbes.remove(id)
                            updated[id] = peer
                        } else {
                            val misses = (missedProbes[id] ?: 0) + 1
                            missedProbes[id] = misses.coerceAtMost(3)
                            if (misses >= 3) updated.remove(id)
                        }
                    }
                    setReachable(updated)
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now >= nextDiscovery && transfer == null) {
                        nextDiscovery = now + 15000
                        val found = try {
                            LanAgentTransfer.discover(wifi).filter { it.id.matches(Regex("[a-f0-9]{64}")) }
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            android.util.Log.w("AI-Lamp", "LAN discovery failed", error)
                            emptyList()
                        }
                        if (visible && transfer == null && LanAgentTransfer.wifi(this) == wifi && LanAgentTransfer.isAllowed(this, wifi)) {
                            recordDiscoveries(found)
                        }
                    }
                }
            }
            delay(1800)
        }
    }

    private suspend fun recordDiscoveries(peers: List<LanAgentTransfer.Peer>) {
        for (peer in peers) {
            lastAddresses[peer.id] = peer.address
            missedProbes.remove(peer.id)
        }
        setReachable(reachable + peers.associateBy { it.id })
        val saved = availability.paired.value.associateBy { it.id }
        for (peer in peers) {
            val previous = saved[peer.id] ?: continue
            if (previous.address != peer.address) availability.updatePeerAddress(peer)
        }
    }

    private fun setReachable(peers: Map<String, LanAgentTransfer.Peer>) {
        if (peers == reachable) return
        reachable = peers
        selected?.let { current -> peers[current.id]?.let { selected = it } }
        renderPaired()
    }

    private fun confirmReplacement(source: LanAgentTransfer.Peer, offerId: String? = null) {
        replacementSource = source
        pendingOffer = offerId
        confirmation.text = getString(R.string.archive_lan_confirm_source, source.name,
            getString(R.string.archive_import_confirm))
        renderNetwork()
    }

    private fun clearConfirmation() {
        replacementSource = null
        pendingOffer = null
    }

    private fun rejectOffer(id: String) {
        scope.launch {
            if (availability.offerState(id, "rejected")) {
                renderOffers(incomingOffers.filterNot { it.optString("id") == id })
            } else {
                status.setText(R.string.archive_lan_failed)
            }
        }
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun label(resource: Int, heading: Boolean = false) = TextView(this).apply {
        setText(resource)
        if (heading) {
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
    }.also(screen::addView)

    private fun button(resource: Int, click: () -> Unit) = Button(this).apply {
        setText(resource)
        setOnClickListener { click() }
    }.also(screen::addView)

    private fun styleTransferAction(button: Button) {
        button.backgroundTintList = android.content.res.ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(ContextCompat.getColor(this, R.color.shell_header),
                ContextCompat.getColor(this, R.color.shell_accent)),
        )
        button.setTextColor(android.graphics.Color.WHITE)
        button.isAllCaps = false
    }

    private fun changeNetworkPermission() {
        val wifi = LanAgentTransfer.wifi(this) ?: return
        val name = LanAgentTransfer.ssid(this, wifi)
        if (name == null) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
                location.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            } else {
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setMessage(R.string.archive_lan_home_ssid_unavailable)
                    .setPositiveButton(android.R.string.ok, null).show()
            }
            return
        }
        val allowed = LanAgentTransfer.isAllowed(this, wifi)
        val message = if (allowed) R.string.archive_lan_revoke_network_question
            else R.string.archive_lan_allow_network_question
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle(name)
            .setMessage(message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(if (allowed) R.string.archive_lan_revoke_network else R.string.archive_lan_allow_network) { _, _ ->
                val current = LanAgentTransfer.wifi(this)
                if (transfer == null && current == wifi && LanAgentTransfer.ssid(this, wifi) == name) {
                    val saved = LanAgentTransfer.homeNetworks(this)
                    val updated = if (allowed) saved - name else saved + name
                    if (!LanAgentTransfer.saveHomeNetworks(this, updated)) {
                        status.setText(R.string.archive_portable_settings_failed)
                    }
                }
                renderNetwork()
            }.show()
    }

    private fun renderNetwork() {
        val wifi = LanAgentTransfer.wifi(this)
        val current = wifi?.let { LanAgentTransfer.ssid(this, it) }
        val allowed = current != null && current in LanAgentTransfer.homeNetworks(this)
        network.text = current ?: getString(
            if (wifi == null) R.string.archive_lan_no_wifi else R.string.archive_lan_home_permission
        )
        network.contentDescription = if (current == null) network.text
            else getString(if (allowed) R.string.archive_lan_network_allowed else R.string.archive_lan_network_denied, current)
        network.setTextColor(ContextCompat.getColor(this, when {
            allowed -> R.color.diagnostic_success
            current != null -> R.color.diagnostic_failure
            else -> R.color.diagnostic_partial
        }))
        network.isEnabled = wifi != null && transfer == null
        if (pendingOffer == null && transfer == null &&
            selected?.let { peer -> availability.paired.value.none { it.id == peer.id } } == true) {
            selected = null
            if (pendingOffer == null) clearConfirmation()
        }
        if (allowed && selected == null && transfer == null) {
            selected = availability.paired.value.mapNotNull { reachable[it.id] }.singleOrNull()
        }
        val idle = transfer == null
        val confirming = idle && replacementSource != null
        val showingOffers = idle && !confirming && incomingOffers.isNotEmpty()
        val choosing = idle && !confirming && !showingOffers && selected?.id in reachable
        val canReplace = replacementSource?.let { it.id in reachable || pendingOffer != null } == true
        deviceHint.visibility = if (allowed && idle && !confirming && !showingOffers && !choosing)
            View.VISIBLE else View.GONE
        offers.visibility = if (showingOffers) View.VISIBLE else View.GONE
        confirmation.visibility = if (confirming) View.VISIBLE else View.GONE
        cancel.visibility = if (confirming || !idle) View.VISIBLE else View.GONE
        receive.visibility = if (activeTransferButton === receive || confirming || choosing) View.VISIBLE else View.GONE
        send.visibility = if (activeTransferButton === send || choosing) View.VISIBLE else View.GONE
        receive.isEnabled = allowed && (choosing || (confirming && canReplace))
        send.isEnabled = allowed && choosing
        receive.setText(when {
            activeTransferButton === receive -> R.string.archive_lan_receiving
            confirming -> R.string.archive_replace_button
            else -> R.string.archive_lan_pull
        })
        send.setText(if (activeTransferButton === send) R.string.archive_lan_sending else R.string.archive_lan_push)
        val activePeer = replacementSource ?: selected
        val target = transferActionsByPeer[activePeer?.id] ?: transferActionsFallback
        if (transferActions.parent !== target) {
            (transferActions.parent as? LinearLayout)?.removeView(transferActions)
            target.addView(transferActions)
        }
    }

    private fun renderPaired() {
        paired.removeAllViews()
        transferActionsByPeer.clear()
        val saved = availability.paired.value
        val pairedIds = saved.map { it.id }.toSet()
        val entries = saved + reachable.values.filter { it.id !in pairedIds }.sortedBy { it.name }
        if (entries.isEmpty()) paired.addView(TextView(this).apply { setText(R.string.archive_lan_devices_empty) })
        for (peer in entries) {
            val available = reachable[peer.id]
            val isPaired = peer.id in pairedIds
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            row.addView(Button(this).apply {
                isAllCaps = false
                isEnabled = available != null && transfer == null
                val pairing = getString(if (isPaired) R.string.archive_lan_paired else R.string.archive_lan_unpaired)
                val presence = getString(if (available != null) R.string.archive_lan_state_available
                    else R.string.archive_lan_state_outside)
                text = getString(R.string.archive_lan_peer_status, peer.name, "$pairing · $presence")
                setTextColor(ContextCompat.getColor(this@LanTransferActivity,
                    if (isPaired && available != null) R.color.diagnostic_success else R.color.diagnostic_failure))
                setOnClickListener {
                    if (transfer != null || replacementSource != null || incomingOffers.isNotEmpty()) return@setOnClickListener
                    val wifi = LanAgentTransfer.wifi(this@LanTransferActivity)
                        ?.takeIf { LanAgentTransfer.isAllowed(this@LanTransferActivity, it) }
                        ?: return@setOnClickListener
                    if (!isPaired) {
                        available?.let { pairOnly(wifi, it) }
                        return@setOnClickListener
                    }
                    selected = available
                    clearConfirmation()
                    status.text = peer.name
                    renderNetwork()
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            if (isPaired) row.addView(Button(this).apply {
                setText(R.string.remote_delete)
                isEnabled = transfer == null
                setOnClickListener {
                    androidx.appcompat.app.AlertDialog.Builder(this@LanTransferActivity)
                        .setMessage(getString(R.string.archive_lan_unpair_confirm, peer.name))
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.remote_delete) { _, _ ->
                            val wifi = LanAgentTransfer.wifi(this@LanTransferActivity)
                                ?.takeIf { LanAgentTransfer.isAllowed(this@LanTransferActivity, it) }
                            val target = reachable[peer.id]
                            runPeerTask(R.string.archive_lan_unpair_working) {
                                check(availability.forget(peer.id))
                                withContext(Dispatchers.Main) {
                                    if (selected?.id == peer.id) {
                                        selected = null
                                        clearConfirmation()
                                    }
                                }
                                if (wifi == null || target == null) {
                                    R.string.archive_lan_unpair_unavailable
                                } else {
                                    try {
                                        LanAgentTransfer.unpair(wifi, target)
                                        R.string.archive_lan_unpaired
                                    } catch (error: java.io.IOException) {
                                        R.string.archive_lan_unpair_unavailable
                                    } catch (error: org.json.JSONException) {
                                        R.string.archive_lan_unpair_unavailable
                                    } catch (error: java.security.GeneralSecurityException) {
                                        R.string.archive_lan_unpair_unavailable
                                    } catch (error: IllegalArgumentException) {
                                        R.string.archive_lan_unpair_unavailable
                                    }
                                }
                            }
                        }.show()
                }
            })
            val card = column().also(paired::addView)
            card.addView(row)
            transferActionsByPeer[peer.id] = card
        }
        renderNetwork()
    }

    private fun renderOffers(requests: List<org.json.JSONObject>) {
        incomingOffers = requests
        if (transfer == null && pendingOffer?.let { id -> requests.none { it.optString("id") == id } } == true) {
            clearConfirmation()
        }
        offers.removeAllViews()
        for (request in requests) {
            val peer = LanAgentTransfer.Peer(request.getString("address"), request.optString("name"),
                request.getString("peer"))
            val id = request.getString("id")
            offers.addView(TextView(this).apply {
                text = getString(R.string.archive_lan_offer_received, peer.name)
            })
            val row = LinearLayout(this)
            row.addView(Button(this).apply {
                setText(R.string.archive_lan_pull)
                styleTransferAction(this)
                setOnClickListener { if (transfer == null) confirmReplacement(peer, id) }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(Button(this).apply {
                setText(R.string.remote_mail_reject)
                setOnClickListener { rejectOffer(id) }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            offers.addView(row)
        }
        renderNetwork()
    }

    private fun pairOnly(wifi: LanAgentTransfer.Wifi, peer: LanAgentTransfer.Peer) {
        runPeerTask(R.string.archive_lan_pair_wait_device) {
            LanAgentTransfer.pair(wifi, peer) {
                LanAgentTransfer.wifi(applicationContext) == wifi && LanAgentTransfer.isAllowed(applicationContext, wifi)
            }
            check(availability.remember(peer))
            withContext(Dispatchers.Main) {
                recordDiscoveries(listOf(peer))
            }
            R.string.archive_lan_paired_done
        }
    }

    private fun offerTransfer(peer: LanAgentTransfer.Peer) {
        val wifi = LanAgentTransfer.wifi(this)?.takeIf { LanAgentTransfer.isAllowed(this, it) } ?: return
        runPeerTask(R.string.archive_lan_pair_wait, send) {
            val stillOnWifi = {
                LanAgentTransfer.wifi(applicationContext) == wifi && LanAgentTransfer.isAllowed(applicationContext, wifi)
            }
            LanAgentTransfer.pair(wifi, peer, stillOnWifi)
            check(availability.remember(peer))
            withContext(Dispatchers.Main) { status.setText(R.string.archive_lan_offer_wait) }
            val result = LanAgentTransfer.offer(wifi, peer, stillOnWifi) { runOnUiThread {
                status.setText(R.string.archive_lan_offer_accepted)
                cancel.isEnabled = false
            } }
            when (result) {
                "done" -> R.string.archive_lan_offer_done
                "rejected" -> R.string.archive_lan_canceled
                else -> throw java.io.IOException("Transfer offer ended: $result")
            }
        }
    }

    private fun runPeerTask(working: Int, action: Button? = null, operation: suspend () -> Int) {
        if (transfer != null) return
        cancel.visibility = View.VISIBLE
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = true
        status.setText(working)
        activeTransferButton = action
        transfer = scope.launch {
            try {
                status.setText(withContext(Dispatchers.IO) { operation() })
            } catch (error: CancellationException) {
                status.setText(R.string.archive_lan_canceled)
                throw error
            } catch (error: Exception) {
                android.util.Log.w("AI-Lamp", "LAN pairing or offer failed", error)
                status.setText(R.string.archive_lan_failed)
            } finally {
                transfer = null
                activeTransferButton = null
                cancel.isEnabled = true
                cancel.visibility = View.GONE
                progress.visibility = View.GONE
                renderPaired()
            }
        }
        renderNetwork()
    }

    private fun startTransfer(source: LanAgentTransfer.Peer, offerId: String? = null) {
        val wifi = LanAgentTransfer.wifi(this)?.takeIf { LanAgentTransfer.isAllowed(this, it) } ?: return
        if (transfer != null) return
        clearConfirmation()
        confirmation.visibility = View.GONE
        receive.isEnabled = false
        cancel.visibility = View.VISIBLE
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = true
        status.setText(R.string.archive_lan_pair_wait)
        activeTransferButton = receive
        transfer = scope.launch {
            var step = R.string.archive_lan_stage_pair
            try {
                withContext(Dispatchers.IO) {
                    var wifiCheck = 0L
                    var available = false
                    val stillOnWifi = {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now >= wifiCheck) {
                            available = LanAgentTransfer.wifi(applicationContext) == wifi &&
                                LanAgentTransfer.isAllowed(applicationContext, wifi)
                            wifiCheck = now + 300
                        }
                        isActive && available
                    }
                    if (offerId != null) check(availability.offerState(offerId, "accepted"))
                    LanAgentTransfer.pair(wifi, source, stillOnWifi)
                    check(availability.remember(source))
                    step = R.string.archive_lan_stage_download
                    withContext(Dispatchers.Main) {
                        renderPaired()
                        status.setText(R.string.archive_lan_preparing_source)
                    }
                    val archive = File.createTempFile("alamp-lan-", ".zip", cacheDir)
                    try {
                        LanAgentTransfer.download(wifi, source, archive, stillOnWifi) { percent ->
                            runOnUiThread {
                                if (transfer?.isActive == true && !importing) {
                                    progress.isIndeterminate = false
                                    progress.progress = percent
                                    status.text = getString(R.string.archive_lan_percent, percent)
                                }
                            }
                        }
                        ensureActive()
                        step = R.string.archive_lan_stage_import
                        withContext(Dispatchers.Main) {
                            importing = true
                            cancel.isEnabled = false
                            progress.isIndeterminate = true
                            status.setText(R.string.archive_unpack)
                        }
                        check(Python.getInstance().getModule("start_gateway").callAttr("import_agent",
                            filesDir.absolutePath, archive.absolutePath, null, null, RemoteCredentialCodec(), true).toBoolean())
                    } finally {
                        archive.delete()
                    }
                }
                if (offerId != null) availability.offerState(offerId, "done")
                setResult(RESULT_OK)
                status.setText(R.string.archive_imported)
            } catch (error: CancellationException) {
                status.setText(R.string.archive_lan_canceled)
                throw error
            } catch (error: Exception) {
                android.util.Log.w("AI-Lamp", "LAN transfer failed during ${getString(step)}", error)
                status.text = getString(R.string.archive_lan_stage_failed, getString(step))
            } finally {
                if (offerId != null) withContext(kotlinx.coroutines.NonCancellable) {
                    runCatching { availability.offerState(offerId, "failed") }
                }
                pendingOffer = null
                transfer = null
                activeTransferButton = null
                importing = false
                cancel.isEnabled = true
                cancel.visibility = View.GONE
                progress.visibility = View.GONE
                receive.setText(R.string.archive_lan_pull)
                renderNetwork()
            }
        }
        renderNetwork()
    }

    override fun onStart() {
        super.onStart()
        visible = true
        renderNetwork()
    }

    override fun onStop() {
        visible = false
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
