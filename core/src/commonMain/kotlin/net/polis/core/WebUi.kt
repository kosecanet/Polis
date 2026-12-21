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
                "notes" -> if (showNotes()) notes(st) else "<p class='empty'>Las notas no se muestran en la web (se puede cambiar en el móvil).</p>"
                else -> messages(st)
            }
        }.getOrElse { "<p class='empty'>No se puede mostrar: ${esc(it.message ?: "error")}</p>" }
        val tab = when (parts[0]) { "orgs", "org", "debate", "poll" -> "orgs"; "notes" -> "notes"; else -> "msgs" }
        // Dentro de una organización todo toma su color, como en la app.
        val orgId = when (parts[0]) { "org", "debate", "poll" -> parts.getOrNull(1); "page" -> if (parts.getOrNull(1) == "o") parts.getOrNull(2) else null; else -> null }
        val accent = orgId?.let { st.orgs[it]?.color }?.let { color(it) }
        val unread = st.conversations.filter { !it.blocked }.sumOf { it.unread }
        return buildString {
            append("<header class='top'><span class='brand'><img src='logo.png' alt=''>Polis</span><nav class='tabs'>")
            tabLink("msgs", "Mensajes", ICON_CHAT, tab, unread)
            tabLink("orgs", "Organizaciones", ICON_GROUPS, tab, 0)
            if (showNotes()) tabLink("notes", "Mis notas", ICON_NOTE, tab, 0)
            append("</nav><span class='me'>@").append(esc(st.registry.handleOf(me ?: ""))).append("</span></header>")
            append("<main")
            if (accent != null) append(" data-accent='").append(accent).append("'")
            append(">").append(main).append("</main>")
        }
    }

    private fun StringBuilder.tabLink(to: String, label: String, icon: String, cur: String, badge: Int) {
        append("<a class='tab").append(if (to == cur) " on" else "").append("' data-a='nav' data-to='").append(to).append("'>")
            .append(icon).append("<span>").append(label).append("</span>")
        if (badge > 0) append("<span class='badge'>").append(if (badge > 99) "99+" else badge.toString()).append("</span>")
        append("</a>")
    }

    private fun StringBuilder.backBar(to: String, title: String, sub: String? = null, pageTo: String? = null) {
        append("<div class='bar'><a class='back' title='Volver' data-a='nav' data-to='").append(attr(to)).append("'>").append(ICON_BACK).append("</a><h2>")
            .append(esc(title))
        if (sub != null) append("<span class='sub'>").append(esc(sub)).append("</span>")
        append("</h2>")
        if (pageTo != null) append("<a class='chip' data-a='nav' data-to='").append(attr(pageTo)).append("'>").append(ICON_PAGE).append("Página</a>")
        append("</div>")
    }

    private fun StringBuilder.avatar(label: String) {
        append("<span class='avatar'>").append(esc(label.take(1).uppercase())).append("</span>")
    }

    private fun StringBuilder.orgBadge(o: OrgView, big: Boolean = false) {
        val cls = if (big) "orgbadge big" else "orgbadge"
        val logo = o.logo?.takeIf { it.mime.startsWith("image/") && it.size <= INLINE_IMAGE }?.let { node.readFile(it) }
        if (logo != null) {
            append("<img class='").append(cls).append("' alt='' src='data:").append(attr(o.logo!!.mime)).append(";base64,").append(std64(logo)).append("'>")
        } else {
            append("<span class='").append(cls).append("' data-accent='").append(color(o.color) ?: DEFAULT_ACCENT).append("'>")
                .append(esc(o.name.take(1).uppercase())).append("</span>")
        }
    }

    private fun messages(st: NodeState): String = buildString {
        val convs = st.conversations.filter { !it.blocked }.sortedByDescending { it.lastTime }
        append("<h2 class='title'>Mensajes</h2>")
        if (convs.isEmpty()) append("<p class='empty'>Aún no hay conversaciones.<br>Para empezar una, usa la app.</p>")
        append("<div class='cards'>")
        for (c in convs) {
            val last = c.messages.lastOrNull()
            val preview = when {
                last == null -> ""
                last.text.isNotBlank() -> (if (last.mine) "Tú: " else "") + last.text
                else -> (if (last.mine) "Tú: " else "") + "📎 ${last.files.size} archivo(s)"
            }
            append("<div class='card' data-a='nav' data-to='chat:").append(attr(c.peer)).append("'>")
            avatar(c.handle)
            append("<div class='body'><div class='name'>@").append(esc(c.handle)).append("</div>")
            if (c.request) append("<div class='meta warn'>Solicitud de mensaje</div>")
            append("<div class='one hint'>").append(esc(preview.take(120))).append("</div></div>")
            append("<div class='when'>").append(last?.let { time(it.time) } ?: "")
            if (c.unread > 0) append("<br><span class='badge'>").append(c.unread).append("</span>")
            append("</div></div>")
        }
        append("</div>")
    }

    private fun chat(st: NodeState, peer: String): String = buildString {
        val c = st.conversations.firstOrNull { it.peer == peer }
        val handle = c?.handle ?: st.registry.handleOf(peer)
        backBar("msgs", "@$handle", pageTo = if (st.registry.pages.containsKey(peer)) "page:u:$peer" else null)
        append("<div class='e2e'>").append(ICON_LOCK).append("Cifrado de extremo a extremo</div>")
        val msgs = c?.messages.orEmpty()
        if (msgs.size > limit) append("<a class='more' data-a='more'>Ver anteriores</a>")
        append("<div class='msgs'>")
        for (m in msgs.takeLast(limit)) bubble(m.text, m.files, m.time, m.mine)
        append("</div>")
        if (c?.unread ?: 0 > 0) append("<p class='hint'><a data-a='read' data-peer='").append(attr(peer)).append("'>Marcar como leído</a></p>")
        composer("send-dm", "Escribe un mensaje", "dm-$peer", mapOf("peer" to peer))
    }

    private fun StringBuilder.composer(action: String, placeholder: String, keep: String, hidden: Map<String, String>) {
        append("<form id='composer' data-a='").append(action).append("'>")
        for ((k, v) in hidden) append("<input type='hidden' name='").append(attr(k)).append("' value='").append(attr(v)).append("'>")
        append("<textarea name='text' data-keep='").append(attr(keep)).append("' placeholder='").append(attr(placeholder)).append("' rows='1'></textarea>")
        append("<button class='send' title='Enviar'>").append(ICON_SEND).append("</button></form>")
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
        append("<a class='file' data-a='file' data-sha='").append(attr(f.sha256)).append("'>").append(ICON_ATTACH).append(esc(f.name))
            .append(" · ").append(size(f.size)).append("</a>")
    }

    private fun notes(st: NodeState): String = buildString {
        append("<h2 class='title'>Mis notas</h2><div class='e2e'>").append(ICON_LOCK).append("Solo en tu móvil · aquí solo se ven mientras dura la sesión</div>")
        if (st.notes.isEmpty()) append("<p class='empty'>Aún no tienes notas.</p>")
        append("<div class='msgs'>")
        for (n in st.notes.takeLast(limit)) {
            append("<div class='msg mine'>")
            if (n.text.isNotBlank()) append("<div class='text'>").append(esc(n.text)).append("</div>")
            for (f in n.files) fileItem(f)
            append("<div class='time'>").append(time(n.time)).append(" · <a data-a='del-note' data-id='").append(attr(n.id)).append("'>borrar</a></div></div>")
        }
        append("</div>")
        composer("add-note", "Escribe una nota", "note", emptyMap())
    }

    private fun orgActivity(o: OrgView): Long = maxOf(
        o.debates.maxOfOrNull { d -> d.posts.lastOrNull()?.time ?: d.time } ?: 0L,
        o.polls.maxOfOrNull { it.time } ?: 0L,
    )

    private fun orgs(st: NodeState): String = buildString {
        val me = st.me ?: ""
        val mine = st.orgs.values.filter { it.isMember(me) }.sortedByDescending { orgActivity(it) }
        val now = nowMillis()
        append("<h2 class='title'>Organizaciones</h2>")
        if (mine.isEmpty()) append("<p class='empty'>No estás en ninguna organización.<br>Para crear una o unirte, usa la app.</p>")
        append("<div class='cards'>")
        for (o in mine) {
            append("<div class='card' data-a='nav' data-to='org:").append(attr(o.orgId)).append("'>")
            orgBadge(o)
            append("<div class='body'><div class='name'>#").append(esc(o.name)).append("</div>")
            if (o.description.isNotBlank()) append("<div class='one hint'>").append(esc(o.description)).append("</div>")
            val open = o.polls.count { it.isOpen(now) }
            val meta = listOfNotNull(o.roleOf(me)?.name?.takeIf { it.isNotBlank() }, "${o.members.size} miembros",
                if (open > 0) "$open votaciones abiertas" else null).joinToString(" · ")
            append("<div class='meta'>").append(esc(meta)).append("</div></div></div>")
        }
        append("</div>")
    }

    private fun org(st: NodeState, orgId: String): String = buildString {
        val o = st.orgs[orgId] ?: return "<p class='empty'>Organización no disponible.</p>"
        val me = st.me ?: ""
        append("<div class='bar'><a class='back' title='Volver' data-a='nav' data-to='orgs'>").append(ICON_BACK).append("</a></div>")
        append("<div class='orghead'>")
        orgBadge(o, big = true)
        append("<div><h2>#").append(esc(o.name)).append("</h2><div class='hint'>")
            .append(esc(listOfNotNull(o.roleOf(me)?.name?.takeIf { it.isNotBlank() }, "${o.members.size} miembros").joinToString(" · "))).append("</div></div></div>")
        if (o.description.isNotBlank()) append("<p class='desc'>").append(esc(o.description)).append("</p>")
        if (o.pages.containsKey(Pages.ORG)) {
            append("<div class='links'><a class='chip' data-a='nav' data-to='page:o:").append(attr(orgId)).append(":'>").append(ICON_PAGE).append("Página</a></div>")
        }
        append("<h3 class='section'>Mesas de debate</h3>")
        if (o.debates.isEmpty()) append("<p class='hint'>No hay mesas todavía.</p>")
        append("<div class='cards'>")
        for (d in o.debates.sortedByDescending { it.posts.lastOrNull()?.time ?: it.time }) {
            append("<div class='card col' data-a='nav' data-to='debate:").append(attr(orgId)).append(':').append(attr(d.id)).append("'><div class='row'><span class='name'>")
                .append(esc(d.title)).append("</span>")
            if (d.closed) append("<span class='chip static'>Cerrada</span>")
            append("</div>")
            if (d.description.isNotBlank()) append("<div class='one'>").append(esc(d.description)).append("</div>")
            append("<div class='meta accent'>@").append(esc(d.authorHandle)).append(" · ").append(d.posts.size).append(" intervenciones · ")
                .append(time(d.posts.lastOrNull()?.time ?: d.time)).append("</div></div>")
        }
        append("</div><h3 class='section'>Votaciones</h3>")
        if (o.polls.isEmpty()) append("<p class='hint'>No hay votaciones todavía.</p>")
        append("<div class='cards'>")
        val now = nowMillis()
        for (p in o.polls.sortedByDescending { it.time }) {
            val open = p.isOpen(now)
            append("<div class='card col' data-a='nav' data-to='poll:").append(attr(orgId)).append(':').append(attr(p.id)).append("'><div class='row'><span class='name'>")
                .append(esc(p.title)).append("</span><span class='chip static'>").append(if (open) "Abierta" else "Cerrada").append("</span></div>")
            append("<div class='meta accent'>").append(if (p.secret) "Voto secreto" else "Voto nominal").append(" · ")
                .append(if (open) "hasta " + time(p.closesAt) else "cerró " + time(p.closesAt)).append("</div></div>")
        }
        append("</div>")
    }

    private fun debate(st: NodeState, orgId: String, debateId: String): String = buildString {
        val o = st.orgs[orgId] ?: return "<p class='empty'>Organización no disponible.</p>"
        val d = o.debates.firstOrNull { it.id == debateId } ?: return "<p class='empty'>Mesa no disponible.</p>"
        backBar("org:$orgId", d.title, "#" + o.name, if (o.pages.containsKey(Pages.debate(debateId))) "page:o:$orgId:d:$debateId" else null)
        if (d.description.isNotBlank()) append("<div class='info'>").append(esc(d.description)).append("</div>")
        if (d.posts.size > limit) append("<a class='more' data-a='more'>Ver anteriores</a>")
        if (d.posts.isEmpty()) append("<p class='empty'>Aún no hay intervenciones.</p>")
        append("<div class='msgs'>")
        for (p in d.posts.takeLast(limit)) bubble(p.text, p.files, p.time, p.author == st.me, p.authorHandle)
        append("</div>")
        if (!d.closed) composer("post", "Escribe en la mesa", "post-$debateId", mapOf("org" to orgId, "debate" to debateId))
        else append("<div class='info'>Esta mesa está cerrada.</div>")
    }

    private fun poll(st: NodeState, orgId: String, pollId: String): String = buildString {
        val o = st.orgs[orgId] ?: return "<p class='empty'>Organización no disponible.</p>"
        val p = o.polls.firstOrNull { it.id == pollId } ?: return "<p class='empty'>Votación no disponible.</p>"
        val now = nowMillis()
        backBar("org:$orgId", p.title, "#" + o.name, if (o.pages.containsKey(Pages.poll(pollId))) "page:o:$orgId:p:$pollId" else null)
        if (p.description.isNotBlank()) append("<p>").append(esc(p.description)).append("</p>")
        append("<div class='links'><span class='chip static'>").append(if (p.secret) "Voto secreto" else "Voto nominal").append("</span><span class='chip static'>")
            .append(if (p.isOpen(now)) "Abierta hasta " + time(p.closesAt) else "Cerrada").append("</span><span class='chip static'>Participación ")
            .append(p.turnout).append("</span></div>")
        val voted = node.hasVoted(orgId, p)
        if (p.isOpen(now) && node.canVoteIn(orgId, p) && !voted) {
            val type = if (p.maxChoices > 1) "checkbox" else "radio"
            append("<form data-a='vote'><input type='hidden' name='org' value='").append(attr(orgId)).append("'><input type='hidden' name='poll' value='").append(attr(pollId)).append("'>")
            p.options.forEachIndexed { i, opt ->
                append("<label class='opt'><input type='").append(type).append("' name='c' value='").append(i).append("'><span>").append(esc(opt)).append("</span></label>")
            }
            if (p.maxChoices > 1) append("<p class='hint'>Puedes elegir hasta ").append(p.maxChoices).append(" opciones.</p>")
            append("<button class='btn'>Votar</button></form>")
        } else if (voted) append("<div class='info'>✓ Ya has votado.</div>")
        if (!p.secret || !p.isOpen(now)) {
            val total = p.tallies.sum().coerceAtLeast(1)
            append("<h3 class='section'>Resultados</h3>")
            p.options.forEachIndexed { i, opt ->
                val n = p.tallies.getOrElse(i) { 0 }
                append("<div class='result'><div class='row'><span>").append(esc(opt)).append("</span><b>").append(n).append("</b></div><div class='track'><div class='fill' data-pct='")
                    .append(n * 100 / total).append("'></div></div></div>")
            }
        } else append("<div class='info'>Los resultados del voto secreto se ven al cerrar.</div>")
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
        backBar(back, "Página", title)
        if (ref == null) { append("<p class='empty'>No hay página.</p>"); return@buildString }
        val doc = node.readPage(ref)
        if (doc == null) { append("<p class='empty'>Descargando la página en el móvil… ").append((node.pageProgress(ref) * 100).toInt()).append(" %</p>"); return@buildString }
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

        private const val DEFAULT_ACCENT = "#1E293B"

        /** Solo colores #rrggbb (vienen de la red): cualquier otra cosa se ignora. */
        fun color(c: String?): String? = c?.trim()?.takeIf { it.length == 7 && it[0] == '#' && it.drop(1).all { ch -> ch in "0123456789abcdefABCDEF" } }

        private fun size(b: Long): String = when {
            b >= 1024 * 1024 -> "${(b * 10 / (1024 * 1024)) / 10.0} MB"
            b >= 1024 -> "${b / 1024} KB"
            else -> "$b B"
        }

        // Iconos de Material (Apache 2.0), los mismos que usa la app.
        private fun icon(d: String) = "<svg class='i' viewBox='0 0 24 24' aria-hidden='true'><path d='$d'/></svg>"
        private val ICON_CHAT = icon("M20 2H4c-1.1 0-1.99.9-1.99 2L2 22l4-4h14c1.1 0 2-.9 2-2V4c0-1.1-.9-2-2-2zM6 9h12v2H6V9zm8 5H6v-2h8v2zm4-6H6V6h12v2z")
        private val ICON_GROUPS = icon("M16 11c1.66 0 2.99-1.34 2.99-3S17.66 5 16 5c-1.66 0-3 1.34-3 3s1.34 3 3 3zm-8 0c1.66 0 2.99-1.34 2.99-3S9.66 5 8 5C6.34 5 5 6.34 5 8s1.34 3 3 3zm0 2c-2.33 0-7 1.17-7 3.5V19h14v-2.5c0-2.33-4.67-3.5-7-3.5zm8 0c-.29 0-.62.02-.97.05 1.16.84 1.97 1.97 1.97 3.45V19h6v-2.5c0-2.33-4.67-3.5-7-3.5z")
        private val ICON_NOTE = icon("M14 2H6c-1.1 0-1.99.9-1.99 2L4 20c0 1.1.89 2 1.99 2H18c1.1 0 2-.9 2-2V8l-6-6zm2 16H8v-2h8v2zm0-4H8v-2h8v2zm-3-5V3.5L18.5 9H13z")
        private val ICON_BACK = icon("M20 11H7.83l5.59-5.59L12 4l-8 8 8 8 1.41-1.41L7.83 13H20v-2z")
        private val ICON_SEND = icon("M2.01 21L23 12 2.01 3 2 10l15 2-15 2z")
        private val ICON_LOCK = icon("M18 8h-1V6c0-2.76-2.24-5-5-5S7 3.24 7 6v2H6c-1.1 0-2 .9-2 2v10c0 1.1.9 2 2 2h12c1.1 0 2-.9 2-2V10c0-1.1-.9-2-2-2zm-6 9c-1.1 0-2-.9-2-2s.9-2 2-2 2 .9 2 2-.9 2-2 2zm3.1-9H8.9V6c0-1.71 1.39-3.1 3.1-3.1 1.71 0 3.1 1.39 3.1 3.1v2z")
        private val ICON_PAGE = icon("M14 2H6c-1.1 0-1.99.9-1.99 2L4 20c0 1.1.89 2 1.99 2H18c1.1 0 2-.9 2-2V8l-6-6zm2 16H8v-2h8v2zm0-4H8v-2h8v2zm-3-5V3.5L18.5 9H13z")
        private val ICON_ATTACH = icon("M16.5 6v11.5c0 2.21-1.79 4-4 4s-4-1.79-4-4V5c0-1.38 1.12-2.5 2.5-2.5s2.5 1.12 2.5 2.5v10.5c0 .55-.45 1-1 1s-1-.45-1-1V6H10v9.5c0 1.38 1.12 2.5 2.5 2.5s2.5-1.12 2.5-2.5V5c0-2.21-1.79-4-4-4S7 2.79 7 5v12.5c0 3.04 2.46 5.5 5.5 5.5s5.5-2.46 5.5-5.5V6h-1.5z")

        /** Base64 normal (el que entienden las URL data:). */
        fun std64(b: ByteArray) = b.b64().replace('-', '+').replace('_', '/')
    }
}
