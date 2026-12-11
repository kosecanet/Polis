package net.polis.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlin.test.Test

/**
 * Medición de escala (fase 0 del plan): genera una red sintética con firmas, cifrado y prueba de
 * trabajo reales y mide cuánto ocupa cada cosa y cuánto tarda recalcular el estado.
 * Informativa: solo se ejecuta con POLIS_BENCH=1 y escribe líneas "BENCH:".
 */
class ScaleBenchmark {
    private class User(val id: Identity) {
        val key = KeyPair(id.signPriv.unb64(), id.signPub.unb64())
        val pseudos = HashMap<String, KeyPair>()
        fun pseudo(orgId: String) = pseudos.getOrPut(orgId) { Crypto.ed25519KeyPair() }
    }

    private class Org(
        val orgId: String, val key0: String, val orgBox: KeyPair, val orgKem: KeyPair,
        val founder: User, val pseudo: KeyPair, val pq: KeyPair, val members: MutableList<User> = ArrayList(),
        val debates: MutableList<String> = ArrayList(), val polls: MutableList<String> = ArrayList(),
        val voted: HashSet<Pair<String, String>> = HashSet(),
    )

    private class Job(val signer: KeyPair, val kind: String, val body: String)

    private val txs = ArrayList<Tx>()
    private val rnd = java.util.Random(7)
    private var clock = nowMillis() - 40_000_000L

    private fun line(s: String) = println("BENCH: $s")

    /** Mina una tanda de transacciones en paralelo; los padres se eligen entre las últimas ya creadas. */
    private fun mine(jobs: List<Job>) = runBlocking {
        val recent = txs.takeLast(30).map { it.id() }
        val created = jobs.map { j ->
            val parents = if (recent.isEmpty()) emptyList() else List(2) { recent[rnd.nextInt(recent.size)] }.distinct()
            clock += 1000
            val t = clock
            async(Dispatchers.Default) { Tx.create(j.signer, parents, j.kind, j.body, t) }
        }.awaitAll()
        txs += created
    }

    private fun msgJob(org: Org, u: User, action: OrgAction): Job {
        val pseudo = if (u === org.founder) org.pseudo else u.pseudo(org.orgId)
        val bytes = InnerMsg.signingBytes(org.orgId, pseudo.public.b64(), action)
        val inner = InnerMsg(u.id.signPub, action, u.id.sign(bytes), u.id.pqSign(bytes))
        val ct = SecretBox.seal(org.key0.unb64(), Pack.z(encodeJson(InnerMsg.serializer(), inner).utf8()), org.orgId.utf8())
        return Job(pseudo, TxKind.MSG, encodeJson(OrgMsg.serializer(), OrgMsg(org.orgId, 0, ct.b64())))
    }

    private fun dmJob(from: User, to: User, text: String): Job {
        val inner = DmInner(from.id.signPub, to.id.signPub, Crypto.randomBytes(12).hex(), text)
        val signed = encodeJson(DmInner.serializer(), inner.copy(sig = from.id.sign(inner.signingBytes()), pqSig = from.id.pqSign(inner.signingBytes()))).utf8()
        return Job(Crypto.ed25519KeyPair(), TxKind.DM, encodeJson(DmTx.serializer(), DmTx.build(signed, listOf(to.id.boxPubs, from.id.boxPubs), emptyList(), Topics.mailboxOf(to.id.signPub))))
    }

    private fun text(n: Int) = buildString { while (length < n) append("Propuesta de la asamblea número ${rnd.nextInt(1000)}. ") }.take(n)

    private fun <T> timed(block: () -> T): Pair<T, Long> {
        block() // calentamiento (JIT)
        val t0 = System.nanoTime()
        val r = block()
        return r to (System.nanoTime() - t0) / 1_000_000
    }

    private fun measure(label: String, me: User) {
        val tangle = Tangle().apply { txs.forEach { add(it, validate = false) } }
        val (ordered, tOrder) = timed { tangle.ordered() }
        val (reg, tReg) = timed { StateBuilder.registry(ordered) }
        val (keys, tKeys) = timed { StateBuilder.collectKeys(ordered, me.id, reg) }
        val (orgs, tOrgs) = timed { keys.keys.mapNotNull { StateBuilder.org(ordered, reg, it, keys[it]) } }
        val (_, tDm) = timed { DirectMessages.conversations(ordered, me.id, reg, orgs) }
        val bytes = txs.sumOf { it.wire().length.toLong() }
        val (_, tValid) = timed { txs.take(500).count { it.isStructurallyValid() } }
        line("[$label] txs=${txs.size} disco=${bytes / 1024} KB · media=${bytes / txs.size} B/tx · orgs del usuario=${orgs.size}")
        line("[$label] recálculo completo: orden=${tOrder} ms · registro=${tReg} ms · claves=${tKeys} ms · organizaciones=${tOrgs} ms · mensajes directos=${tDm} ms · TOTAL=${tOrder + tReg + tKeys + tOrgs + tDm} ms")
        line("[$label] validar al recibir: ${"%.2f".format(tValid / 500.0)} ms/tx")
        // Con la caché criptográfica llena (lo normal cuando llega algo nuevo): se recalcula sin repetir descifrados ni firmas.
        val memo = CryptoMemo()
        fun pipeline(): Long {
            val t0 = System.nanoTime()
            val o = tangle.ordered()
            val r = StateBuilder.registry(o, memo)
            val k = StateBuilder.collectKeys(o, me.id, r, memo)
            val v = k.keys.mapNotNull { StateBuilder.org(o, r, it, k[it], memo) }
            DirectMessages.conversations(o, me.id, r, v, memo)
            return (System.nanoTime() - t0) / 1_000_000
        }
        val cold = pipeline()
        pipeline()
        val warm = pipeline()
        line("[$label] con caché: primer recálculo=${cold} ms · siguientes=${warm} ms · entradas en caché=${memo.size}")
    }

    @Test
    fun scale() {
        if (System.getenv("POLIS_BENCH") != "1") return
        // Usuarios (permiten que les añadan para simplificar las altas).
        val users = List(60) { User(Identity.create("u$it").copy(allowAdd = true)) }
        mine(users.map { Job(it.key, TxKind.USER, encodeJson(RegisterUser.serializer(), it.id.registration())) })

        // Organizaciones, cada una con 20 miembros, un debate y repartos de claves.
        val roles = RolePresets.generic
        val orgs = List(6) { i ->
            val founder = users[i]
            val pseudo = Crypto.ed25519KeyPair()
            val pq = Crypto.mldsaKeyPair()
            val orgBox = Crypto.x25519KeyPair()
            val orgKem = Crypto.mlkemKeyPair()
            val salt = Crypto.randomBytes(16).b64()
            val orgId = CreateOrg.deriveId(pseudo.public.b64(), orgBox.public.b64(), orgKem.public.b64(), salt, pq.public.b64())
            Org(orgId, Crypto.randomBytes(32).b64(), orgBox, orgKem, founder, pseudo, pq).also {
                it.members += founder
                it.members += users.filter { u -> u !== founder }.shuffled(rnd).take(19)
            }.also { o ->
                txs.size // (sin efecto)
                mine(listOf(Job(pseudo, TxKind.ORG, encodeJson(CreateOrg.serializer(),
                    CreateOrg(orgId, "org$i", orgBox.public.b64(), orgKem.public.b64(), salt, keyCommit(o.key0), OrgAccess.REQUEST, pq.public.b64())))))
            }
        }
        mine(orgs.map { msgJob(it, it.founder, OrgAction.Found("", roles, roles.maxBy { r -> r.rank }.id)) })
        mine(orgs.flatMap { o -> o.members.drop(1).map { m -> msgJob(o, o.founder, OrgAction.AddMember(m.id.signPub, m.id.boxPub, "miembro", m.id.kemPub)) } })
        mine(orgs.map { o ->
            val km = encodeJson(KeyMaterial.serializer(), KeyMaterial(o.orgId, o.orgBox.private.b64(), o.orgBox.public.b64(),
                mapOf(0 to listOf(o.key0)), GrantScope.ORG, o.orgKem.private.b64(), o.orgKem.public.b64())).utf8()
            Job(o.pseudo, TxKind.GRANT, encodeJson(KeyGrant.serializer(), KeyGrant.build(o.orgId, 0, km, o.members.map { it.id.boxPubs })))
        })

        // Tamaños de muestra por tipo (incluye papeleta secreta e inscripción en voto secreto).
        val o0 = orgs[0]
        val sampleSizes = mapOf(
            "registro @usuario" to txs.first { it.kind == TxKind.USER },
            "reparto de claves (20 miembros)" to txs.first { it.kind == TxKind.GRANT },
        ).mapValues { it.value.wire() }.toMutableMap()
        fun sample(label: String, job: Job) { sampleSizes[label] = Tx.create(job.signer, emptyList(), job.kind, job.body).wire() }
        sample("mensaje en debate (200 caracteres)", msgJob(o0, o0.founder, OrgAction.Post("d", text(200))))
        sample("voto nominal", msgJob(o0, o0.founder, OrgAction.Vote("p", listOf(1))))
        sample("mensaje directo (200 caracteres)", dmJob(users[0], users[1], text(200)))
        val vk = Crypto.mldsaKeyPair()
        val ballotSig = Crypto.mldsaSign(vk.private, SecretBallot.message(o0.orgId, "p", listOf(0))).b64()
        val ballot = encodeJson(SecretBallot.serializer(), SecretBallot("p", listOf(0), vk.public.b64(), ballotSig))
        sample("papeleta secreta", Job(Crypto.ed25519KeyPair(), TxKind.BALLOT,
            encodeJson(OrgMsg.serializer(), OrgMsg(o0.orgId, 0, SecretBox.seal(o0.key0.unb64(), Pack.z(ballot.utf8()), o0.orgId.utf8()).b64()))))
        var onion = SecretBallot.keyHashOf(vk.public.b64()).utf8()
        repeat(3) { onion = SealedBox.seal(users[it].id.boxPubs, onion) }
        sample("inscripción voto secreto (3 mezcladores)", msgJob(o0, o0.founder, OrgAction.VoteRegister("p", onion.b64())))
        // En disco va el texto; por la red, la trama comprimida (antes de cifrarla).
        sampleSizes.forEach { (k, v) -> line("tamaño: $k = ${v.length} B (por la red ${Pack.z(Wire.TxData(listOf(v)).encode()).size} B)") }

        // Actividad: debates, mensajes, votaciones nominales y mensajes directos.
        mine(orgs.map { o -> val d = Crypto.randomBytes(8).hex(); o.debates += d; msgJob(o, o.founder, OrgAction.CreateDebate(d, "Debate", "")) })
        val me = orgs[0].members[1]
        val checkpoints = listOf(1_500, 5_000, 12_000)
        for (target in checkpoints) {
            while (txs.size < target) {
                val batch = List(64) {
                    val r = rnd.nextInt(100)
                    val o = orgs[rnd.nextInt(orgs.size)]
                    val u = o.members[rnd.nextInt(o.members.size)]
                    when {
                        r < 15 -> { val to = users[rnd.nextInt(users.size)]; dmJob(u, if (to === u) users[(users.indexOf(u) + 1) % users.size] else to, text(120)) }
                        r < 18 || o.polls.isEmpty() -> {
                            val p = Crypto.randomBytes(8).hex(); o.polls += p
                            msgJob(o, o.founder, OrgAction.CreatePoll(p, "¿Aprobamos?", "", listOf("Sí", "No"), 1, false, clock + 30_000_000L, 0))
                        }
                        r < 35 && (o.polls.last() to u.id.signPub) !in o.voted -> {
                            o.voted += o.polls.last() to u.id.signPub
                            msgJob(o, u, OrgAction.Vote(o.polls.last(), listOf(rnd.nextInt(2))))
                        }
                        else -> msgJob(o, u, OrgAction.Post(o.debates.last(), text(80 + rnd.nextInt(300))))
                    }
                }
                mine(batch)
            }
            measure("${txs.size}", me)
        }
    }
}
