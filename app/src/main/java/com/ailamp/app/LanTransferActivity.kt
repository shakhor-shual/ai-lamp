package com.ailamp.app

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
import androidx.appcompat.app.AlertDialog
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
    private lateinit var network: TextView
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
    private lateinit var restoreDatabase: Button
    private lateinit var roleStatus: TextView
    private lateinit var cancel: Button
    private var selected: LanAgentTransfer.Peer? = null
    private var transfer: Job? = null
    private var activeTransferButton: Button? = null
    private var importing = false
    private var visible = false
    private var replacementSource: LanAgentTransfer.Peer? = null
    private var incomingOffers = emptyList<org.json.JSONObject>()
    private var pendingOffer: String? = null
    private var ownsRole = false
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
        network = label(R.string.archive_lan_state_starting)
        roleStatus = label(R.string.archive_lan_role_unknown)
        label(R.string.archive_lan_devices, heading = true)
        paired = column().also(screen::addView)
        offers = column().also(screen::addView)
        confirmation = label(R.string.archive_import_confirm).apply { visibility = View.GONE }
        receive = button(R.string.archive_lan_pull) {
            val source = replacementSource
            if (source != null) startTransfer(source, pendingOffer)
            else selected?.let { confirmReplacement(it) }
        }.apply { visibility = View.GONE }
        restoreDatabase = button(R.string.archive_lan_restore_database) {
            val source = replacementSource ?: selected ?: return@button
            AlertDialog.Builder(this)
                .setTitle(R.string.archive_lan_restore_database)
                .setMessage(getString(R.string.archive_lan_restore_confirm, source.name))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.archive_replace_button) { _, _ ->
                    startTransfer(source, pendingOffer, databaseOnly = true)
                }.show()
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
        for (control in listOf(confirmation, receive, restoreDatabase, cancel, progress)) {
            screen.removeView(control)
            transferActions.addView(control)
        }
        styleTransferAction(receive)
        styleTransferAction(restoreDatabase)
        deviceHint = label(R.string.archive_lan_choose_device)
        status = TextView(this).also(screen::addView)
        setContentView(ScrollView(this).apply { addView(screen) })
        renderNetwork()
        scope.launch { availability.state.collect { renderNetwork() } }
        scope.launch { availability.paired.collect { renderPaired() } }
        scope.launch { availability.offers.collect(::renderOffers) }
        scope.launch { monitorAvailability() }
        scope.launch {
            while (true) {
                val owner = withContext(Dispatchers.IO) {
                    runCatching {
                        if (!Python.isStarted()) null
                        else Python.getInstance().getModule("agent_sync_android")
                            .callAttr("status", filesDir.absolutePath)?.toString()
                    }.getOrNull()
                }
                roleStatus.text = when {
                    availability.activeLocally.value -> getString(R.string.archive_lan_role_local)
                    owner.isNullOrEmpty() -> getString(R.string.archive_lan_role_unknown)
                    owner == LanAgentTransfer.id() -> getString(R.string.archive_lan_role_here)
                    else -> getString(R.string.archive_lan_role_peer,
                        availability.paired.value.firstOrNull { it.id == owner }?.name ?: owner.take(8))
                }
                val localOwner = !owner.isNullOrEmpty() && owner == LanAgentTransfer.id()
                if (ownsRole != localOwner) {
                    ownsRole = localOwner
                    renderNetwork()
                }
                delay(1500)
            }
        }
    }

    private suspend fun monitorAvailability() {
        var networks = emptyList<LanAgentTransfer.Wifi>()
        var nextDiscovery = 0L
        while (kotlin.coroutines.coroutineContext.isActive) {
            val interfaces = LanAgentTransfer.interfaces(this)
            if (interfaces != networks) {
                networks = interfaces
                nextDiscovery = 0L
                lastAddresses.clear()
                missedProbes.clear()
                setReachable(emptyMap())
                renderNetwork()
            }
            val devices = (availability.paired.value + reachable.values).distinctBy { it.id }
            if (visible && interfaces.isNotEmpty() && transfer == null) {
                val ids = devices.map { it.id }.toSet()
                val addresses = devices.associate { it.id to (lastAddresses[it.id] ?: it.address) }
                val results = withContext(Dispatchers.IO) {
                    coroutineScope {
                        addresses.map { (id, address) ->
                            async { id to LanAgentTransfer.probeAny(this@LanTransferActivity, address, timeout = 1200)?.takeIf { it.id == id } }
                        }.awaitAll()
                    }
                }
                if (visible && LanAgentTransfer.interfaces(this) == interfaces) {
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
                            LanAgentTransfer.discoverAll(this@LanTransferActivity).filter { it.id.matches(Regex("[a-f0-9]{64}")) }
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            android.util.Log.w("AI-Lamp", "LAN discovery failed", error)
                            emptyList()
                        }
                        if (visible && transfer == null && LanAgentTransfer.interfaces(this) == interfaces) {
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

    private fun renderNetwork() {
        val wifi = LanAgentTransfer.wifi(this)
        val allowed = wifi != null && availability.state.value == LanAvailability.State.AVAILABLE
        val label = when {
            wifi == null -> R.string.archive_lan_no_wifi
            allowed -> R.string.archive_lan_network_ready
            availability.state.value == LanAvailability.State.FAILED -> R.string.archive_lan_state_failed
            else -> R.string.archive_lan_state_starting
        }
        network.setText(label)
        network.setTextColor(ContextCompat.getColor(this,
            if (allowed) R.color.diagnostic_success else R.color.diagnostic_partial))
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
        val canRestore = ownsRole && (choosing || (confirming && canReplace))
        restoreDatabase.visibility = if (activeTransferButton === restoreDatabase || canRestore) View.VISIBLE else View.GONE
        restoreDatabase.isEnabled = allowed && canRestore
        receive.isEnabled = allowed && (choosing || (confirming && canReplace))
        receive.setText(when {
            activeTransferButton === receive -> R.string.archive_lan_receiving
            confirming -> R.string.archive_replace_button
            else -> R.string.archive_lan_pull
        })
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
                    val wifi = available?.let { LanAgentTransfer.forAddress(this@LanTransferActivity, it.address) }
                        ?: return@setOnClickListener
                    if (!isPaired) {
                        pairOnly(wifi, checkNotNull(available))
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
                            val target = reachable[peer.id]
                            val wifi = target?.let { LanAgentTransfer.forAddress(this@LanTransferActivity, it.address) }
                            runPeerTask(R.string.archive_lan_unpair_working) {
                                check(availability.forget(peer.id))
                                withContext(Dispatchers.Main) {
                                    if (selected?.id == peer.id) {
                                        selected = null
                                        clearConfirmation()
                                    }
                                }
                                if (wifi == null) {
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
            LanAgentTransfer.pair(this@LanTransferActivity, wifi, peer) {
                wifi in LanAgentTransfer.interfaces(applicationContext)
            }
            check(availability.remember(peer))
            withContext(Dispatchers.Main) {
                recordDiscoveries(listOf(peer))
            }
            R.string.archive_lan_paired_done
        }
    }

    private fun runPeerTask(working: Int, operation: suspend () -> Int) {
        if (transfer != null) return
        cancel.visibility = View.VISIBLE
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = true
        status.setText(working)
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

    private fun startTransfer(source: LanAgentTransfer.Peer, offerId: String? = null, databaseOnly: Boolean = false) {
        val wifi = LanAgentTransfer.forAddress(this, source.address) ?: return
        if (transfer != null) return
        clearConfirmation()
        confirmation.visibility = View.GONE
        receive.isEnabled = false
        cancel.visibility = View.VISIBLE
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = true
        status.setText(R.string.archive_lan_pair_wait)
        activeTransferButton = if (databaseOnly) restoreDatabase else receive
        transfer = scope.launch {
            var step = R.string.archive_lan_stage_pair
            try {
                withContext(Dispatchers.IO) {
                    var wifiCheck = 0L
                    var available = false
                    val stillOnWifi = {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now >= wifiCheck) {
                            available = wifi in LanAgentTransfer.interfaces(applicationContext)
                            wifiCheck = now + 300
                        }
                        isActive && available
                    }
                    if (offerId != null) check(availability.offerState(offerId, "accepted"))
                    LanAgentTransfer.pair(this@LanTransferActivity, wifi, source, stillOnWifi)
                    check(availability.remember(source))
                    step = R.string.archive_lan_stage_download
                    withContext(Dispatchers.Main) {
                        renderPaired()
                        status.setText(R.string.archive_lan_preparing_source)
                    }
                    val agentId = Python.getInstance().getModule("agent_sync_android")
                        .callAttr("current_agent")?.toString()
                    val mode = LanAgentTransfer.transferMode(wifi, source, agentId)
                    if (databaseOnly && (!mode.synchronize || agentId.isNullOrEmpty())) {
                        throw java.io.IOException(getString(R.string.archive_lan_restore_mismatch))
                    }
                    if (!databaseOnly && mode.synchronize && !agentId.isNullOrEmpty()) {
                        if (mode.runtimeRole in setOf("local", "passive")) {
                            throw java.io.IOException(getString(R.string.archive_lan_source_not_owner))
                        }
                        withContext(Dispatchers.Main) {
                            importing = true
                            cancel.isEnabled = false
                        }
                        availability.receiveAgent(wifi, source, agentId)
                        return@withContext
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
                        if (databaseOnly) {
                            check(Python.getInstance().getModule("agent_sync_android").callAttr("restore_paired_database",
                                filesDir.absolutePath, archive.absolutePath, LanAgentTransfer.id(), agentId).toBoolean())
                            return@withContext
                        }
                        val gateway = Python.getInstance().getModule("start_gateway")
                        val sourceRole = mode.sourceRole
                        check(gateway.callAttr("import_agent", filesDir.absolutePath, archive.absolutePath,
                            null, null, RemoteCredentialCodec(), true, sourceRole?.agentId,
                            source.id, sourceRole?.epoch).toBoolean())
                        if (sourceRole != null) {
                            check(gateway.callAttr("wait_until_ready", 30.0).toBoolean())
                            withContext(Dispatchers.Main) { status.setText(R.string.agent_handoff_in_progress) }
                            availability.receiveAgent(wifi, source, sourceRole.agentId)
                        }
                    } finally {
                        archive.delete()
                    }
                }
                if (offerId != null) availability.offerState(offerId, "done")
                setResult(RESULT_OK)
                status.setText(if (databaseOnly) R.string.archive_lan_database_restored else R.string.archive_imported)
            } catch (error: CancellationException) {
                status.setText(R.string.archive_lan_canceled)
                throw error
            } catch (error: Exception) {
                android.util.Log.w("AI-Lamp", "LAN transfer failed during ${getString(step)}", error)
                status.text = when (error.message) {
                    getString(R.string.archive_lan_restore_mismatch), getString(R.string.archive_lan_source_not_owner) -> error.message
                    else -> getString(R.string.archive_lan_stage_failed, getString(step))
                }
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
