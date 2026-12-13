package app.cryptoapp

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** A vault on a server: the SMB [share] ("" for WebDAV) and the folder [path] inside it that holds vault.cryptomator. */
data class VaultLink(val share: String = "", val path: String = "") {
    val name get() = path.substringAfterLast('/').ifEmpty { share.ifEmpty { "Vault" } }
    val where get() = listOf(share, path).filter { it.isNotEmpty() }.joinToString(" / ").ifEmpty { "Top folder" }
}

/**
 * A saved server and its vaults. [pass] is the Keystore-sealed password (see Secret.kt), "" when none is saved.
 * Type "local" is a folder on the phone picked with Android's folder picker: [url] is its tree URI, [title] its name.
 */
data class Server(
    val type: String = "dav", val url: String = "", val user: String = "", val pass: String = "",
    val vaults: List<VaultLink> = emptyList(), val title: String = "",
) {
    val smb get() = type == "smb"
    val local get() = type == "local"
    val proto get() = when (type) { "smb" -> "SMB"; "local" -> "Phone"; else -> "WebDAV" }
    val host get() = when { smb -> url; local -> title.ifEmpty { "Folder on this phone" }; else -> url.toHttpUrlOrNull()?.host ?: url }
    val label get() = if (user.isEmpty()) proto else "$proto · $user"
}

private val gson = Gson()
private val LEGACY = listOf("type", "server", "share", "user", "vaultPath", "pass") // 1.x: one connection in separate keys

/** Servers saved as [json]; without it, the one connection 1.x saved, read through [old]. */
internal fun loadServers(json: String?, old: (String) -> String?): List<Server> {
    if (json != null) return gson.fromJson(json, Array<Server>::class.java).toList()
    val url = old("server").orEmpty().trim()
    if (url.isEmpty()) return emptyList()
    val type = if (old("type") == "smb") "smb" else "dav"
    val link = VaultLink(if (type == "smb") old("share").orEmpty().trim() else "", old("vaultPath").orEmpty().trim('/', ' '))
    return listOf(Server(type, url, old("user").orEmpty(), old("pass").orEmpty(), listOf(link)))
}

internal fun serversJson(list: List<Server>): String = gson.toJson(list)

private fun SharedPreferences.saveServers(list: List<Server>) =
    edit().putString("servers", serversJson(list)).apply { LEGACY.forEach { remove(it) } }.apply()

/**
 * The sealed password an edited server keeps. A saved password belongs to one exact connection:
 * once its protocol, URL or user changes it is dropped, so it never reaches another server.
 */
internal fun keptPass(old: Server?, new: Server, forget: Boolean): String =
    if (old != null && !forget && old.type == new.type && old.url == new.url && old.user == new.user) old.pass else ""

/**
 * What to store after a successful unlock: "" for nothing, the [saved] (sealed) password when it was used as is,
 * or the [typed] one sealed. [used] is the password the unlock actually sent.
 */
internal fun passToSave(keep: Boolean, typed: String, used: String, saved: String, seal: (String) -> String): String = when {
    !keep || used.isEmpty() -> ""
    typed.isEmpty() -> saved
    else -> seal(typed)
}

private sealed interface Screen {
    data object Home : Screen
    data class EditServer(val s: Int) : Screen // s = -1: new server
    data class EditVault(val s: Int, val v: Int) : Screen // v = -1: new vault
    data class Unlock(val s: Int, val v: Int) : Screen
}

/** Start screen: saved servers with their vaults, their editors, and unlocking a vault. */
@Composable
fun Vaults(onUnlocked: (Session) -> Unit) {
    val prefs = LocalContext.current.getSharedPreferences("conn", Context.MODE_PRIVATE)
    val resolver = LocalContext.current.contentResolver
    var servers by remember { mutableStateOf(loadServers(prefs.getString("servers", null)) { prefs.getString(it, null) }) }
    fun save(list: List<Server>) { servers = list; prefs.saveServers(list) }
    fun put(s: Int, srv: Server) = save(servers.toMutableList().also { it[s] = srv })
    var screen by remember { mutableStateOf<Screen>(Screen.Home) }
    val home = { screen = Screen.Home }
    BackHandler(screen != Screen.Home, home)

    when (val sc = screen) {
        Screen.Home -> Home(servers, onOpen = { s, v -> screen = Screen.Unlock(s, v) },
            onServer = { screen = Screen.EditServer(it) }, onVault = { s, v -> screen = Screen.EditVault(s, v) })
        is Screen.EditServer -> ServerForm(servers.getOrNull(sc.s), onBack = home,
            onSave = { srv ->
                if (sc.s < 0) { save(servers + srv); screen = Screen.EditVault(servers.lastIndex, -1) } // a new server needs a vault next
                else { put(sc.s, srv); home() }
            },
            onDelete = {
                val gone = servers[sc.s]
                save(servers.filterIndexed { i, _ -> i != sc.s })
                // hand back the folder access, unless another saved server still uses that folder
                if (gone.local && servers.none { it.url == gone.url }) try {
                    resolver.releasePersistableUriPermission(Uri.parse(gone.url),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                } catch (_: SecurityException) {} // already gone, e.g. the folder was deleted
                home()
            })
        is Screen.EditVault -> {
            val srv = servers[sc.s]
            VaultForm(srv, srv.vaults.getOrNull(sc.v), onBack = home,
                onSave = { link ->
                    put(sc.s, srv.copy(vaults = if (sc.v < 0) srv.vaults + link else srv.vaults.toMutableList().also { it[sc.v] = link }))
                    home()
                },
                onDelete = { put(sc.s, srv.copy(vaults = srv.vaults.filterIndexed { i, _ -> i != sc.v })); home() })
        }
        is Screen.Unlock -> {
            val srv = servers[sc.s]
            UnlockForm(srv, srv.vaults[sc.v], onBack = home, onPass = { put(sc.s, servers[sc.s].copy(pass = it)) }, onUnlocked = onUnlocked)
        }
    }
}

@Composable
private fun Home(servers: List<Server>, onOpen: (Int, Int) -> Unit, onServer: (Int) -> Unit, onVault: (Int, Int) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).heightIn(min = maxHeight).padding(horizontal = 20.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(Modifier.padding(horizontal = 8.dp).padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Box(Modifier.size(48.dp).background(Mid.Accent, RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
                    Icon(Glyph.Lock, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
                }
                Column {
                    Text("Goodview", fontFamily = Grotesk, fontWeight = FontWeight.Bold, fontSize = 28.sp, color = Mid.Text)
                    Text(if (servers.isEmpty()) "Add a server to get started" else "Pick a vault to unlock", fontSize = 14.sp, color = Mid.Muted)
                }
            }
            if (servers.isEmpty()) Text(
                "Goodview opens Cryptomator vaults on a WebDAV server or an SMB share. Add the server first, then the vault folders on it.",
                fontSize = 15.sp, color = Mid.Muted, modifier = Modifier.padding(horizontal = 8.dp),
            )
            servers.forEachIndexed { s, srv ->
                Column(Modifier.fillMaxWidth().background(Mid.Surface, RoundedCornerShape(18.dp)).padding(vertical = 6.dp)) {
                    Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(srv.host, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Mid.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(srv.label, fontSize = 13.sp, color = Mid.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        IconButton(onClick = { onServer(s) }) {
                            Icon(Glyph.Edit, contentDescription = "Edit server ${srv.host}", tint = Mid.Muted, modifier = Modifier.size(20.dp))
                        }
                    }
                    HorizontalDivider(Modifier.padding(vertical = 4.dp), color = Mid.Line)
                    srv.vaults.forEachIndexed { v, link ->
                        Row(
                            Modifier.fillMaxWidth().clickable { onOpen(s, v) }.padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            IconTile(Glyph.Lock, Mid.AccentSoft)
                            Column(Modifier.weight(1f)) {
                                Text(link.name, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = Mid.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(link.where, fontSize = 13.sp, color = Mid.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            IconButton(onClick = { onVault(s, v) }) {
                                Icon(Glyph.Edit, contentDescription = "Edit vault ${link.name}", tint = Mid.Muted, modifier = Modifier.size(20.dp))
                            }
                        }
                    }
                    TextButton(onClick = { onVault(s, -1) }, modifier = Modifier.padding(start = 4.dp)) {
                        Icon(Glyph.Plus, contentDescription = null, tint = Mid.AccentSoft, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Add vault", color = Mid.AccentSoft, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    }
                }
            }
            // the main action is picking a vault, so "Add server" steps back once there is one
            val big = Modifier.fillMaxWidth().height(54.dp)
            if (servers.isEmpty()) Button(onClick = { onServer(-1) }, shape = RoundedCornerShape(16.dp), modifier = big) {
                Text("Add server", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            } else OutlinedButton(onClick = { onServer(-1) }, shape = RoundedCornerShape(16.dp), modifier = big) {
                Text("Add server", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Mid.Text)
            }
            Spacer(Modifier.weight(1f))
            Text("Locks by itself after 5 minutes in the background", fontSize = 12.sp, color = Mid.Muted,
                textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
        }
    }
}

/** Back button, title and a scrolling column: the layout of every form. */
@Composable
private fun Form(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) = Column(Modifier.fillMaxSize()) {
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) { Icon(Glyph.Back, contentDescription = "Back", tint = Mid.Text) }
        Text(title, fontFamily = Grotesk, fontWeight = FontWeight.Bold, fontSize = 24.sp, color = Mid.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 28.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp), content = content)
}

@Composable
private fun Field(label: String, value: String, onChange: (String) -> Unit, hint: String? = null, isError: Boolean = false) = OutlinedTextField(
    value, onChange, Modifier.fillMaxWidth(), label = { Text(label) }, supportingText = hint?.let { { Text(it) } },
    isError = isError, singleLine = true, shape = RoundedCornerShape(14.dp),
)

@Composable
private fun PasswordField(label: String, state: TextFieldState, hint: String? = null) = OutlinedSecureTextField(
    state, Modifier.fillMaxWidth(), label = { Text(label) }, supportingText = hint?.let { { Text(it) } }, shape = RoundedCornerShape(14.dp),
)

@Composable
private fun MainButton(text: String, enabled: Boolean = true, onClick: () -> Unit) =
    Button(onClick, Modifier.fillMaxWidth().height(54.dp), enabled = enabled, shape = RoundedCornerShape(16.dp)) {
        Text(text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
    }

@Composable
private fun ServerForm(old: Server?, onBack: () -> Unit, onSave: (Server) -> Unit, onDelete: () -> Unit) {
    var type by remember { mutableStateOf(old?.type ?: "dav") }
    var url by remember { mutableStateOf(old?.url.orEmpty()) }
    var user by remember { mutableStateOf(old?.user.orEmpty()) }
    var title by remember { mutableStateOf(old?.title.orEmpty()) }
    var forget by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val smb = type == "smb"
    val local = type == "local"
    val u = url.trim()
    val draft = if (local) Server(type, u, vaults = old?.vaults.orEmpty(), title = title) else Server(type, u, user, vaults = old?.vaults.orEmpty())
    val kept = keptPass(old, draft, forget)
    val keepPass = kept.isNotEmpty()
    val badUrl = type == "dav" && u.isNotEmpty() && u.toHttpUrlOrNull() == null
    val resolver = LocalContext.current.contentResolver
    // access to the picked folder, kept across restarts (no storage permission needed); write lets the user add and delete files
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val rw = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            try { resolver.takePersistableUriPermission(uri, rw) } // a read-only source grants no write: then read only
            catch (_: SecurityException) { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            url = uri.toString(); title = treeName(resolver, uri)
        }
    }

    Form(if (old == null) "Add server" else "Edit server", onBack) {
        // fixed once the server exists: its vaults' share fields only make sense for its protocol
        if (old == null) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Pill("WebDAV", type == "dav") { type = "dav" }
            Pill("SMB", smb) { type = "smb" }
            Pill("This phone", local) { type = "local" }
        } else Text(if (old.local) "Folder on this phone" else "${old.proto} server", fontSize = 14.sp, color = Mid.Muted)
        if (local) {
            Row(
                Modifier.fillMaxWidth().background(Mid.Surface, RoundedCornerShape(18.dp)).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                IconTile(Glyph.Folder, Mid.AccentSoft)
                Text(if (u.isEmpty()) "No folder chosen" else title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                    color = if (u.isEmpty()) Mid.Muted else Mid.Text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                TextButton(onClick = { pick.launch(null) }) {
                    Text(if (u.isEmpty()) "Choose" else "Change", color = Mid.AccentSoft, fontWeight = FontWeight.SemiBold)
                }
            }
            Text("Pick the folder that holds your vaults, or a vault folder itself. Phone storage, SD cards and apps that share " +
                "their files with Android all work. Goodview only reads it.", fontSize = 14.sp, color = Mid.Muted)
        } else {
            if (smb) Field("Host", url, { url = it }, "Name or IP address, e.g. nas.local")
            else Field("WebDAV URL", url, { url = it }, if (badUrl) "Enter a full URL starting with https://" else "e.g. https://cloud.example.com/remote.php/dav/files/me/", badUrl)
            Field("Username", user, { user = it }, if (smb) "Empty for guest access" else null)
        }
        if (!local) when {
            keepPass -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Password saved on this device", fontSize = 14.sp, color = Mid.Muted, modifier = Modifier.weight(1f))
                TextButton(onClick = { forget = true }) { Text("Forget", color = Mid.AccentSoft, fontWeight = FontWeight.SemiBold) }
            }
            old?.pass?.isNotEmpty() == true -> Text("The saved password will be forgotten.", fontSize = 14.sp, color = Mid.Muted)
            else -> Text("You enter the password when you unlock a vault, and can let the app remember it there.", fontSize = 14.sp, color = Mid.Muted)
        }
        MainButton(if (old == null) "Next: add a vault" else "Save", enabled = u.isNotEmpty() && !badUrl) {
            onSave(draft.copy(pass = kept))
        }
        if (old != null) TextButton(onClick = { confirmDelete = true }, Modifier.fillMaxWidth()) { Text("Delete server", color = Mid.Error) }
    }
    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        confirmButton = { TextButton(onClick = onDelete) { Text("Delete", color = Mid.Error) } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel", color = Mid.Text) } },
        title = { Text("Delete ${old!!.host}?") },
        text = { Text(if (old!!.local) "The folder and its vaults leave this list. Nothing in the folder is changed."
            else "The server, its saved password and its vaults leave this list. Nothing on the server is changed.") },
        containerColor = Mid.Surface,
    )
}

@Composable
private fun VaultForm(srv: Server, old: VaultLink?, onBack: () -> Unit, onSave: (VaultLink) -> Unit, onDelete: () -> Unit) {
    var share by remember { mutableStateOf(old?.share.orEmpty()) }
    var path by remember { mutableStateOf(old?.path.orEmpty()) }
    Form(if (old == null) "Add vault" else "Edit vault", onBack) {
        Text("On ${srv.host} · ${srv.proto}", fontSize = 14.sp, color = Mid.Muted)
        if (srv.smb) Field("Share", share, { share = it })
        Field("Vault folder", path, { path = it },
            "The folder that contains vault.cryptomator, e.g. Photos/Vault. Empty for the top folder" +
                when { srv.smb -> " of the share."; srv.local -> " you picked."; else -> "." })
        MainButton(if (old == null) "Add vault" else "Save", enabled = !srv.smb || share.isNotBlank()) {
            onSave(VaultLink(if (srv.smb) share.trim() else "", path.replace('\\', '/').trim('/', ' ')))
        }
        // only the bookmark goes: a slip costs nothing, so no confirmation
        if (old != null) TextButton(onClick = onDelete, Modifier.fillMaxWidth()) { Text("Remove from list", color = Mid.Error) }
    }
}

@Composable
private fun UnlockForm(srv: Server, link: VaultLink, onBack: () -> Unit, onPass: (String) -> Unit, onUnlocked: (Session) -> Unit) {
    val saved = remember(srv.pass) { unseal(srv.pass) } // null: none saved, or it can't be decrypted on this device
    // plain remember, not rememberTextFieldState: that one is saveable and would put passwords into saved instance state
    val pass = remember { TextFieldState() }
    val vaultPass = remember { TextFieldState() }
    var keep by remember { mutableStateOf(srv.pass.isNotEmpty()) }
    var askPass by remember { mutableStateOf(saved == null) } // also after a failed unlock, in case the saved password is outdated
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val resolver = LocalContext.current.contentResolver

    Form(link.name, onBack) {
        Row(
            Modifier.fillMaxWidth().background(Mid.Surface, RoundedCornerShape(18.dp)).padding(12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            IconTile(Glyph.Server, Mid.AccentSoft)
            Column(Modifier.weight(1f)) {
                Text(srv.host, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Mid.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${srv.proto} · ${link.where}", fontSize = 13.sp, color = Mid.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (askPass && srv.user.isNotEmpty()) {
            PasswordField("Server password", pass, if (saved != null) "Leave empty to use the saved password" else null)
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).toggleable(keep, role = Role.Checkbox) { keep = it },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(keep, onCheckedChange = null, modifier = Modifier.padding(12.dp))
                Text("Remember server password on this device", fontSize = 14.sp, color = Mid.Text)
            }
        }
        PasswordField("Vault password", vaultPass)
        error?.let { Text(it, color = Mid.Error, fontSize = 14.sp) }
        MainButton(if (busy) "Unlocking…" else "Unlock", enabled = !busy) {
            busy = true; error = null
            val typed = pass.text.toString()
            val p = typed.ifEmpty { saved.orEmpty() }
            val vp = vaultPass.text.toString()
            // the vault password is never stored; the server password only if asked, Keystore-encrypted
            val sealed = passToSave(keep, typed, p, srv.pass) { runCatching { seal(it) }.getOrDefault("") }
            scope.launch {
                try {
                    val vault = withContext(Dispatchers.IO) {
                        val remote: Remote = when {
                            srv.smb -> Smb(srv.url, link.share, srv.user, p)
                            srv.local -> docTree(resolver, Uri.parse(srv.url))
                            else -> WebDav(srv.url, srv.user, p)
                        }
                        val v = try { Vault(remote, link.path, vp) } catch (t: Throwable) { remote.close(); throw t }
                        // user left (Back) while unlocking: nobody will ever close this vault, so do it now
                        if (!isActive) v.close()
                        v
                    }
                    if (sealed != srv.pass) onPass(sealed) // saved only once it worked, so a typo is never remembered
                    onUnlocked(Session(vault, link.name, srv.proto))
                } catch (t: Throwable) {
                    error = t.message ?: t.toString()
                    askPass = true
                }
                busy = false
            }
        }
    }
}
