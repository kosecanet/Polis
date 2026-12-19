package net.polis.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Pantallas de la web, generadas en el móvil. El navegador solo pinta este HTML y devuelve las
 * acciones: los elementos con `data-a` (y sus `data-*`) y los formularios con `data-a`.
 *
 * Todo lo que viene de la red se escapa; además la web prohíbe los scripts en línea (CSP), así que
 * aunque algo se colara no se ejecutaría.
 */
class WebUi(
    private val node: PolisNode,
    private val time: (Long) -> String,
    private val showNotes: () -> Boolean,
) {
    var route: String = "msgs"
        private set
    /** Archivos que se pueden descargar desde la pantalla actual. */
    private val files = HashMap<String, FileRef>()
    private var limit = 60

    class Reply(val message: JsonObject? = null)

    // ------------------------------------------------------------------ acciones

    suspend fun handle(a: String, v: JsonObject): Reply {
        fun s(k: String) = (v[k] as? JsonPrimitive)?.content.orEmpty()
        fun list(k: String): List<String> = when (val e = v[k]) {
            is JsonArray -> e.mapNotNull { (it as? JsonPrimitive)?.content }
            is JsonPrimitive -> listOf(e.content)
            else -> emptyList()
        }
        when (a) {
            "nav" -> { route = s("to").take(300); limit = 60 }
            "more" -> limit += 100
            "send-dm" -> { val t = s("text"); if (t.isNotBlank()) node.sendMessage(s("peer"), t, emptyList()) }
            "read" -> node.markRead(s("peer"))
            "add-note" -> { if (!showNotes()) error("Las notas no se muestran en la web"); val t = s("text"); if (t.isNotBlank()) node.addNote(t, emptyList()) }
            "del-note" -> { if (!showNotes()) error("Las notas no se muestran en la web"); node.deleteNote(s("id")) }
            "post" -> { val t = s("text"); if (t.isNotBlank()) node.post(s("org"), s("debate"), t, emptyList()) }
            "vote" -> {
                val choices = list("c").mapNotNull { it.toIntOrNull() }
                require(choices.isNotEmpty()) { "Elige una opción" }
                node.vote(s("org"), s("poll"), choices)
                return Reply(toast("Voto enviado"))
            }
            "file" -> {
                val f = files[s("sha")] ?: error("Archivo no disponible")
                val bytes = node.readFile(f) ?: error("El archivo aún se está descargando en el móvil")
                return Reply(buildJsonObject { put("t", "file"); put("name", f.name); put("mime", f.mime); put("data", bytes.b64()) })
            }
            else -> error("Acción desconocida")
        }
        return Reply()
    }

    private fun toast(text: String) = buildJsonObject { put("t", "toast"); put("text", text) }

    // ------------------------------------------------------------------ pantallas

    fun render(): String {
        files.clear()
        val st = node.state.value
        val me = st.me
        val parts = route.split(':')
        val main = runCatching {
            when (parts[0]) {
                "chat" -> chat(st, parts.getOrElse(1) { "" })
                "orgs" -> orgs(st)
                "org" -> org(st, parts.getOrElse(1) { "" })
                "debate" -> debate(st, parts.getOrElse(1) { "" }, parts.getOrElse(2) { "" })
                "poll" -> poll(st, parts.getOrElse(1) { "" }, parts.getOrElse(2) { "" })
                "page" -> page(st, parts.drop(1))
                "notes" -> if (showNotes()) notes(st) else "<p class='hint'>Las notas no se muestran en la web (se puede cambiar en el móvil).</p>"
                else -> messages(st)
            }
        }.getOrElse { "<p class='hint'>No se puede mostrar: ${esc(it.message ?: "error")}</p>" }
        val tab = when (parts[0]) { "orgs", "org", "debate", "poll" -> "orgs"; "notes" -> "notes"; else -> "msgs" }
        return buildString {
            append("<nav class='tabs'>")
            tabLink("msgs", "Mensajes", tab)
            tabLink("orgs", "Organizaciones", tab)
            if (showNotes()) tabLink("notes", "Mis notas", tab)
            append("<span class='me'>@").append(esc(st.registry.handleOf(me ?: ""))).append("</span></nav>")
            append("<main>").append(main).append("</main>")
        }
    }

    private fun StringBuilder.tabLink(to: String, label: String, cur: String) {
        append("<a class='tab").append(if (to == cur) " on" else "").append("' data-a='nav' data-to='").append(to).append("'>")
            .append(label).append("</a>")
    }

    private fun messages(st: NodeState): String = buildString {
        val convs = st.conversations.filter { !it.blocked }.sortedByDescending { it.lastTime }
        append("<h2>Mensajes</h2>")
        if (convs.isEmpty()) append("<p class='hint'>Aún no hay conversaciones.</p>")
        append("<ul class='list'>")
        for (c in convs) {
            val last = c.messages.lastOrNull()
            append("<li data-a='nav' data-to='chat:").append(attr(c.peer)).append("'><b>@").append(esc(c.handle)).append("</b>")
            if (c.unread > 0) append(" <span class='badge'>").append(c.unread).append("</span>")
            if (c.request) append(" <span class='hint'>· solicitud</span>")
            append("<div class='hint'>").append(esc(last?.text?.take(80) ?: "")).append(" · ").append(last?.let { time(it.time) } ?: "").append("</div></li>")
        }
        append("</ul>")
    }

    private fun chat(st: NodeState, peer: String): String = buildString {
        val c = st.conversations.firstOrNull { it.peer == peer }
        val handle = c?.handle ?: st.registry.handleOf(peer)
        append("<div class='bar'><a data-a='nav' data-to='msgs'>← Mensajes</a><h2>@").append(esc(handle)).append("</h2>")
        if (st.registry.pages.containsKey(peer)) append("<a data-a='nav' data-to='page:u:").append(attr(peer)).append("'>Página</a>")
        append("</div>")
        val msgs = c?.messages.orEmpty()
        if (msgs.size > limit) append("<a class='more' data-a='more'>Ver anteriores</a>")
        append("<div class='msgs'>")
        for (m in msgs.takeLast(limit)) bubble(m.text, m.files, m.time, m.mine)
        append("</div>")
        if (c?.unread ?: 0 > 0) append("<a class='hint' data-a='read' data-peer='").append(attr(peer)).append("'>Marcar como leído</a>")
        append("<form id='composer' data-a='send-dm'><input type='hidden' name='peer' value='").append(attr(peer)).append("'>")
        append("<textarea name='text' data-keep='dm-").append(attr(peer)).append("' placeholder='Escribe un mensaje' rows='2'></textarea><button>Enviar</button></form>")
    }

    private fun StringBuilder.bubble(text: String, refs: List<FileRef>, t: Long, mine: Boolean, author: String? = null) {
        append("<div class='msg").append(if (mine) " mine" else "").append("'>")
        if (author != null) append("<div class='who'>@").append(esc(author)).append("</div>")
        if (text.isNotBlank()) append("<div class='text'>").append(esc(text)).append("</div>")
        for (f in refs) fileItem(f)
        append("<div class='time'>").append(time(t)).append("</div></div>")
    }

    private fun StringBuilder.fileItem(f: FileRef) {
        files[f.sha256] = f
        val bytes = if (f.mime.startsWith("image/") && f.size <= INLINE_IMAGE) node.readFile(f) else null
        if (bytes != null) append("<img class='inline' alt='").append(attr(f.name)).append("' src='data:").append(attr(f.mime)).append(";base64,")
            .append(std64(bytes)).append("'>")
        append("<a class='file' data-a='file' data-sha='").append(attr(f.sha256)).append("'>📎 ").append(esc(f.name))
            .append(" (").append(f.size / 1024).append(" KB)</a>")
    }

    private fun notes(st: NodeState): String = buildString {
        append("<h2>Mis notas</h2><p class='hint'>Se guardan solo en tu móvil. Aquí solo se ven mientras dura la sesión.</p><div class='msgs'>")
        for (n in st.notes.takeLast(limit)) {
            append("<div class='msg mine'>")
            if (n.text.isNotBlank()) append("<div class='text'>").append(esc(n.text)).append("</div>")
            for (f in n.files) fileItem(f)
            append("<div class='time'>").append(time(n.time)).append(" · <a data-a='del-note' data-id='").append(attr(n.id)).append("'>borrar</a></div></div>")
        }
        append("</div><form id='composer' data-a='add-note'><textarea name='text' data-keep='note' placeholder='Escribe una nota' rows='2'></textarea><button>Guardar</button></form>")
    }

    private fun orgs(st: NodeState): String = buildString {
        val me = st.me ?: ""
        val mine = st.orgs.values.filter { it.isMember(me) }.sortedBy { it.name }
        append("<h2>Organizaciones</h2>")
        if (mine.isEmpty()) append("<p class='hint'>No estás en ninguna organización. Para unirte, usa la app.</p>")
        append("<ul class='list'>")
        for (o in mine) {
            append("<li data-a='nav' data-to='org:").append(attr(o.orgId)).append("'><b>#").append(esc(o.name)).append("</b><div class='hint'>")
                .append(o.members.size).append(" miembros · ").append(o.debates.size).append(" mesas · ").append(o.polls.size).append(" votaciones</div></li>")
        }
        append("</ul>")
    }

    private fun org(st: NodeState, orgId: String): String = buildString {
        val o = st.orgs[orgId] ?: return "<p class='hint'>Organización no disponible.</p>"
        append("<div class='bar'><a data-a='nav' data-to='orgs'>← Organizaciones</a><h2>#").append(esc(o.name)).append("</h2>")
        if (o.pages.containsKey(Pages.ORG)) append("<a data-a='nav' data-to='page:o:").append(attr(orgId)).append(":'>Página</a>")
        append("</div>")
        if (o.description.isNotBlank()) append("<p>").append(esc(o.description)).append("</p>")
        append("<h3>Mesas de debate</h3><ul class='list'>")
        for (d in o.debates.sortedByDescending { it.posts.lastOrNull()?.time ?: it.time }) {
            append("<li data-a='nav' data-to='debate:").append(attr(orgId)).append(':').append(attr(d.id)).append("'><b>").append(esc(d.title)).append("</b>")
            if (d.closed) append(" <span class='hint'>(cerrada)</span>")
            append("<div class='hint'>").append(d.posts.size).append(" mensajes</div></li>")
        }
        append("</ul><h3>Votaciones</h3><ul class='list'>")
        val now = nowMillis()
        for (p in o.polls.sortedByDescending { it.time }) {
            append("<li data-a='nav' data-to='poll:").append(attr(orgId)).append(':').append(attr(p.id)).append("'><b>").append(esc(p.title)).append("</b><div class='hint'>")
                .append(if (p.isOpen(now)) "abierta hasta " + time(p.closesAt) else "cerrada").append(if (p.secret) " · secreta" else "").append("</div></li>")
        }
        append("</ul>")
    }

    private fun debate(st: NodeState, orgId: String, debateId: String): String = buildString {
        val o = st.orgs[orgId] ?: return "<p class='hint'>Organización no disponible.</p>"
        val d = o.debates.firstOrNull { it.id == debateId } ?: return "<p class='hint'>Mesa no disponible.</p>"
        append("<div class='bar'><a data-a='nav' data-to='org:").append(attr(orgId)).append("'>← #").append(esc(o.name)).append("</a><h2>")
            .append(esc(d.title)).append("</h2>")
        if (o.pages.containsKey(Pages.debate(debateId))) append("<a data-a='nav' data-to='page:o:").append(attr(orgId)).append(":d:").append(attr(debateId)).append("'>Página</a>")
        append("</div>")
        if (d.description.isNotBlank()) append("<p class='hint'>").append(esc(d.description)).append("</p>")
        if (d.posts.size > limit) append("<a class='more' data-a='more'>Ver anteriores</a>")
        append("<div class='msgs'>")
        for (p in d.posts.takeLast(limit)) bubble(p.text, p.files, p.time, p.author == st.me, p.authorHandle)
        append("</div>")
        if (!d.closed) {
            append("<form id='composer' data-a='post'><input type='hidden' name='org' value='").append(attr(orgId)).append("'><input type='hidden' name='debate' value='")
                .append(attr(debateId)).append("'><textarea name='text' data-keep='post-").append(attr(debateId)).append("' placeholder='Escribe en la mesa' rows='2'></textarea><button>Enviar</button></form>")
        }
    }

    private fun poll(st: NodeState, orgId: String, pollId: String): String = buildString {
        val o = st.orgs[orgId] ?: return "<p class='hint'>Organización no disponible.</p>"
        val p = o.polls.firstOrNull { it.id == pollId } ?: return "<p class='hint'>Votación no disponible.</p>"
        val now = nowMillis()
        append("<div class='bar'><a data-a='nav' data-to='org:").append(attr(orgId)).append("'>← #").append(esc(o.name)).append("</a><h2>")
            .append(esc(p.title)).append("</h2>")
        if (o.pages.containsKey(Pages.poll(pollId))) append("<a data-a='nav' data-to='page:o:").append(attr(orgId)).append(":p:").append(attr(pollId)).append("'>Página</a>")
        append("</div>")
        if (p.description.isNotBlank()) append("<p>").append(esc(p.description)).append("</p>")
        append("<p class='hint'>").append(if (p.secret) "Voto secreto" else "Voto nominal").append(" · ")
            .append(if (p.isOpen(now)) "abierta hasta " + time(p.closesAt) else "cerrada").append(" · participación ").append(p.turnout).append("</p>")
        val voted = node.hasVoted(orgId, p)
        if (p.isOpen(now) && node.canVoteIn(orgId, p) && !voted) {
            val type = if (p.maxChoices > 1) "checkbox" else "radio"
            append("<form data-a='vote'><input type='hidden' name='org' value='").append(attr(orgId)).append("'><input type='hidden' name='poll' value='").append(attr(pollId)).append("'>")
            p.options.forEachIndexed { i, opt ->
                append("<label class='opt'><input type='").append(type).append("' name='c' value='").append(i).append("'> ").append(esc(opt)).append("</label>")
            }
            if (p.maxChoices > 1) append("<p class='hint'>Hasta ").append(p.maxChoices).append(" opciones.</p>")
            append("<button>Votar</button></form>")
        } else if (voted) append("<p>Ya has votado.</p>")
        if (!p.secret || !p.isOpen(now)) {
            append("<h3>Resultados</h3><ul class='results'>")
            p.options.forEachIndexed { i, opt ->
                append("<li>").append(esc(opt)).append(": <b>").append(p.tallies.getOrElse(i) { 0 }).append("</b></li>")
            }
            append("</ul>")
        } else append("<p class='hint'>Los resultados del voto secreto se ven al cerrar.</p>")
    }

    private fun page(st: NodeState, parts: List<String>): String = buildString {
        val (ref, back, title) = when (parts.getOrNull(0)) {
            "u" -> {
                val who = parts.getOrElse(1) { "" }
                node.openUserPage(who)
                Triple(st.registry.pages[who], "chat:$who", "@" + st.registry.handleOf(who))
            }
            else -> {
                val orgId = parts.getOrElse(1) { "" }
                val target = parts.drop(2).joinToString(":")
                val o = st.orgs[orgId]
                Triple(o?.pages?.get(target), "org:$orgId", "#" + (o?.name ?: ""))
            }
        }
        append("<div class='bar'><a data-a='nav' data-to='").append(attr(back)).append("'>← Volver</a><h2>Página · ").append(esc(title)).append("</h2></div>")
        if (ref == null) { append("<p class='hint'>No hay página.</p>"); return@buildString }
        val doc = node.readPage(ref)
        if (doc == null) { append("<p class='hint'>Descargando la página en el móvil… ").append((node.pageProgress(ref) * 100).toInt()).append(" %</p>"); return@buildString }
        append("<article class='page'>")
        if (doc.title.isNotBlank()) append("<h1>").append(esc(doc.title)).append("</h1>")
        for (b in doc.blocks) {
            when (b.type) {
                Pages.H1 -> append("<h2>").append(rich(b.text)).append("</h2>")
                Pages.H2 -> append("<h3>").append(rich(b.text)).append("</h3>")
                Pages.LI -> append("<ul><li>").append(rich(b.text)).append("</li></ul>")
                Pages.QUOTE -> append("<blockquote>").append(rich(b.text)).append("</blockquote>")
                Pages.IMG -> ref.images.getOrNull(b.image)?.let { f ->
                    val bytes = node.readFile(f)
                    append("<figure>")
                    if (bytes != null) append("<img src='data:").append(attr(f.mime)).append(";base64,").append(std64(bytes)).append("' alt='").append(attr(b.text)).append("'>")
                    if (b.text.isNotBlank()) append("<figcaption>").append(esc(b.text)).append("</figcaption>")
                    append("</figure>")
                }
                else -> append("<p>").append(rich(b.text)).append("</p>")
            }
        }
        append("</article>")
    }

    private fun rich(text: String) = buildString {
        for ((t, b, i) in Pages.spans(text)) {
            if (b) append("<b>"); if (i) append("<i>")
            append(esc(t))
            if (i) append("</i>"); if (b) append("</b>")
        }
    }

    companion object {
        const val INLINE_IMAGE = 400 * 1024

        fun esc(s: String): String = buildString(s.length + 8) {
            for (c in s) when (c) {
                '<' -> append("&lt;"); '>' -> append("&gt;"); '&' -> append("&amp;")
                '"' -> append("&quot;"); '\'' -> append("&#39;"); '`' -> append("&#96;")
                else -> append(c)
            }
        }

        fun attr(s: String) = esc(s)

        /** Base64 normal (el que entienden las URL data:). */
        fun std64(b: ByteArray) = b.b64().replace('-', '+').replace('_', '/')
    }
}
