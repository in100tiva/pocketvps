package dev.pocketvps

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Tela única no vocabulário visual do app Notes: monocromático, cartões brancos de cantos largos,
 * um cartão preto de destaque, abas em pílula e ações em sheets que sobem de baixo.
 * Motion só para mudança de estado (toque, abrir/fechar sheet), ease-out, e desligado quando o
 * sistema pede menos animação.
 */
class MainActivity : Activity() {
    private val bg = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var root: FrameLayout
    private lateinit var heroTitle: TextView
    private lateinit var heroSub: TextView
    private lateinit var heroAddr: TextView
    private lateinit var subtitle: TextView
    private lateinit var list: LinearLayout
    private lateinit var fab: TextView
    private val tabViews = ArrayList<TextView>()
    private var tab = 0
    private var sheet: Sheet? = null
    private var toastView: TextView? = null

    private val reduceMotion get() = !ValueAnimator.areAnimatorsEnabled()
    private val ease = PathInterpolator(0.22f, 0.9f, 0.3f, 1f)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Engine.init(this)
        VpsService.start(this)
        // Status and memory-guard notices need this on Android 13+; the system asks only while it is undecided.
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR

        root = FrameLayout(this).apply { setBackgroundColor(BG) }
        val content = LinearLayout(this).noClip().apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(28), dp(20), dp(120)) }
        root.addView(ScrollView(this).noClip().apply { isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER; addView(content) })
        setContentView(root)

        // topo
        content.addView(row(
            text("PocketVPS", 15f, INK, bold = true).apply { layoutParams = weight() },
            round(R.drawable.ic_laptop, dark = true, desc = "Conectar o computador") { connectSheet() },
        ))
        content.addView(text("Seu servidor", 34f, INK, bold = true).apply { letterSpacing = -0.015f; setPadding(0, dp(18), 0, 0) })
        subtitle = text("", 14f, GRAY).also { content.addView(it) }

        // cartão preto de destaque
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(22), dp(22), dp(20))
            background = rounded(INK, dp(30).toFloat())
            elevation = dp(6).toFloat()
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) }
        }
        heroTitle = text("", 24f, PAPER, bold = true).also { hero.addView(it) }
        heroSub = text("", 14f, WHITE_DIM).also { hero.addView(it) }
        heroAddr = text("", 13f, WHITE_DIM, mono = true).apply { setPadding(0, dp(10), 0, dp(6)) }.also { hero.addView(it) }
        val lan = VpsService.prefs(this).getBoolean("lan", false)
        hero.addView(toggleRow("Permitir acesso pelo Wi‑Fi", "Outros aparelhos da sua rede conseguem usar", lan, dark = true) { on ->
            VpsService.prefs(this).edit().putBoolean("lan", on).apply()
            VpsService.start(this, VpsService.ACTION_RESTART_API)
            main.postDelayed({ refresh() }, 600)
            toast(if (on) "Acesso pelo Wi‑Fi ligado" else "Acesso pelo Wi‑Fi desligado")
        })
        hero.addView(row(
            pill("Conectar o PC", Style.LIGHT) { connectSheet() }.apply { layoutParams = weight() },
            pill("Manter ligado", Style.DARK_GHOST) { askBattery() }.apply { layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) } },
        ).apply { setPadding(0, dp(14), 0, 0) })
        content.addView(hero)

        // abas
        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(5), dp(5), dp(5), dp(5))
            background = rounded(0xFFDEDEDE.toInt(), dp(999).toFloat())
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(28) }
        }
        listOf("Serviços", "Baixados").forEachIndexed { i, label ->
            val t = text(label, 14f, GRAY, bold = true).apply {
                gravity = Gravity.CENTER; minHeight = dp(44); layoutParams = weight()
                pressable(this, 0.96f)
                setOnClickListener { if (tab != i) { tab = i; haptic(this); refresh(animate = true) } }
            }
            tabViews += t; tabs.addView(t)
        }
        content.addView(tabs)
        list = LinearLayout(this).noClip().apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(16), 0, 0) }
        content.addView(list)

        // botão flutuante
        fab = text("+", 28f, PAPER).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(INK) }
            elevation = dp(10).toFloat()
            pressable(this, 0.92f)
            setOnClickListener { haptic(this); if (tab == 0) newServiceSheet(null) else downloadSheet() }
        }
        root.addView(fab, FrameLayout.LayoutParams(dp(60), dp(60), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(22), dp(28)) })

        Engine.listener = { runOnUiThread { refresh() } }
        refresh()
        enter(content)
    }

    override fun onResume() { super.onResume(); refresh() }

    override fun onDestroy() { Engine.listener = null; bg.shutdown(); super.onDestroy() }

    @Deprecated("Android back")
    @Suppress("DEPRECATION")
    override fun onBackPressed() { val s = sheet; if (s != null) s.close() else super.onBackPressed() }

    // ---------------- conteúdo ----------------

    private fun refresh(animate: Boolean = false) {
        val services = Engine.containers()
        val up = services.count { Engine.isRunning(it.getString("Id")) }
        val lan = VpsService.prefs(this).getBoolean("lan", false)
        subtitle.text = "Neste celular · ${Build.MODEL}"
        heroTitle.text = when (up) { 0 -> "Pronto para usar"; 1 -> "1 serviço no ar"; else -> "$up serviços no ar" }
        heroSub.text = if (VpsService.apiStatus.contains("falhou")) "O servidor não conseguiu ligar. Feche e abra o app."
            else if (services.isEmpty()) "Crie um serviço no botão +" else "Servidor ligado e funcionando"
        heroAddr.text = if (lan) "No Wi‑Fi: ${VpsService.lanIp() ?: "sem rede"}" else "Só pelo cabo USB"
        tabViews.forEachIndexed { i, t ->
            t.setTextColor(if (i == tab) PAPER else GRAY)
            t.background = if (i == tab) rounded(INK, dp(999).toFloat()) else null
        }
        fab.contentDescription = if (tab == 0) "Novo serviço" else "Baixar"
        list.removeAllViews()
        if (tab == 0) {
            if (services.isEmpty()) list.addView(empty("Nenhum serviço ainda", "Um serviço é um programa rodando aqui, como um site ou uma API. Toque em + para criar o primeiro."))
            services.forEach { list.addView(serviceCard(it)) }
        } else {
            val images = Engine.images()
            if (images.isEmpty()) list.addView(empty("Nada baixado", "Baixe um pacote pronto, como python ou node, para criar serviços com ele. Toque em +."))
            images.forEach { list.addView(imageCard(it)) }
        }
        if (animate) enter(list)
    }

    private fun serviceCard(c: JSONObject): View {
        val id = c.getString("Id"); val up = Engine.isRunning(id)
        val health = Engine.health(id)?.status.takeIf { up }
        return card {
            addView(row(
                text(c.getString("Name"), 21f, INK, serif = true).apply { layoutParams = weight(); maxLines = 2; ellipsize = TextUtils.TruncateAt.END },
                badge(when { !up -> "Parado"; health == "unhealthy" -> "Com problema"; health == "starting" -> "Ligando"; else -> "No ar" },
                    when { !up -> BadgeStyle.OFF; health == "unhealthy" -> BadgeStyle.BAD; else -> BadgeStyle.ON }),
            ))
            addView(text(friendlyImage(c.getString("Image")), 13.5f, GRAY).apply { setPadding(0, dp(2), 0, 0) })
            addView(text(if (up) "Ligado ${ptAgo(c.getJSONObject("State").optString("StartedAt"))}" else lastExit(c), 12.5f, GRAY).apply { setPadding(0, dp(14), 0, 0) })
            setOnClickListener { haptic(this); serviceSheet(id) }
        }
    }

    private fun imageCard(i: JSONObject): View {
        val tags = i.getJSONArray("RepoTags").strings()
        return card {
            addView(row(
                text(tags.firstOrNull()?.let(::friendlyImage) ?: "Sem nome", 21f, INK, serif = true).apply { layoutParams = weight(); maxLines = 2; ellipsize = TextUtils.TruncateAt.END },
                badge("%.0f MB".format(i.optLong("Size") / 1e6), BadgeStyle.OFF),
            ))
            addView(text("Baixado ${ptAgo(isoFromEpoch(i.optLong("Pulled") / 1000))}", 12.5f, GRAY).apply { setPadding(0, dp(12), 0, 0) })
            setOnClickListener { haptic(this); imageSheet(i) }
        }
    }

    // ---------------- sheets ----------------

    private fun serviceSheet(id: String) {
        val c = runCatching { Engine.container(id) }.getOrNull() ?: return
        val up = Engine.isRunning(id)
        Sheet(c.getString("Name")).apply {
            body.addView(text(if (up) "No ar ${ptAgo(c.getJSONObject("State").optString("StartedAt"))} · ${friendlyImage(c.getString("Image"))}"
                else "${lastExit(c)} · ${friendlyImage(c.getString("Image"))}", 14f, GRAY).apply { setPadding(0, 0, 0, dp(18)) })
            body.addView(pill(if (up) "Desligar" else "Ligar", Style.PRIMARY, full = true) {
                work(if (up) "Desligando…" else "Ligando…") { if (up) Engine.stop(id) else Engine.start(id); if (up) "${c.getString("Name")} desligado" else "${c.getString("Name")} ligado" }
                close()
            })
            body.addView(gap(8))
            body.addView(pill("Ver atividade", Style.GHOST, full = true) { close(); activitySheet(id) })
            body.addView(gap(8))
            body.addView(pill("Abrir terminal", Style.GHOST, full = true) { close(); terminalSheet(id) })
            body.addView(gap(8))
            var armed = false
            body.addView(pill("Apagar serviço", Style.DANGER, full = true).also { b ->
                b.setOnClickListener {
                    haptic(b)
                    if (!armed) { armed = true; b.text = "Toque de novo para apagar"; return@setOnClickListener }
                    work("Apagando…") { Engine.remove(id, true); "Serviço apagado" }
                    close()
                }
            })
            body.addView(label("Detalhes"))
            val mounts = c.optJSONArray("Mounts").objects().joinToString { "${it.optString("Name").ifEmpty { "pasta" }} → ${it.getString("Destination")}" }
            body.addView(mono(buildString {
                append("comando  ").append((listOf(c.getString("Path")) + c.getJSONArray("Args").strings()).joinToString(" ").take(160))
                if (mounts.isNotEmpty()) append("\ndados    ").append(mounts)
                append("\nreinicia ").append(if (c.optString("RestartPolicy") in listOf("always", "unless-stopped")) "sozinho" else "não")
            }))
            show()
        }
    }

    private fun activitySheet(id: String) {
        val c = runCatching { Engine.container(id) }.getOrNull() ?: return
        Sheet("Atividade").apply {
            body.addView(text("O que ${c.getString("Name")} escreveu por último. Atualiza sozinho.", 14f, GRAY).apply { setPadding(0, 0, 0, dp(14)) })
            val box = mono("")
            body.addView(box)
            val tick = object : Runnable {
                override fun run() {
                    bg.execute {
                        val txt = runCatching { Engine.logFile(id).let { f -> if (f.exists()) f.readText().takeLast(6000) else "" } }.getOrDefault("")
                        runOnUiThread { box.text = txt.ifBlank { "Nada por enquanto." } }
                    }
                    main.postDelayed(this, 2000)
                }
            }
            onClose = { main.removeCallbacks(tick) }
            show(); tick.run()
        }
    }

    private fun terminalSheet(id: String) {
        val c = runCatching { Engine.container(id) }.getOrNull() ?: return
        Sheet("Terminal").apply {
            body.addView(text("Os comandos rodam dentro de ${c.getString("Name")}.", 14f, GRAY).apply { setPadding(0, 0, 0, dp(14)) })
            val field = field("ex.: ls /  ou  apk add curl")
            val out = mono("")
            body.addView(field)
            body.addView(gap(10))
            body.addView(pill("Rodar", Style.PRIMARY, full = true) {
                val cmd = field.text.toString().ifBlank { return@pill }
                out.text = "Rodando…"
                bg.execute {
                    val (code, txt) = runCatching { Engine.exec(id, listOf("/bin/sh", "-c", cmd)) }.getOrElse { -1 to (it.message ?: "erro") }
                    runOnUiThread { out.text = txt.ifBlank { "(sem saída)" } + if (code == 0) "" else "\n[terminou com código $code]" }
                }
            })
            body.addView(gap(14)); body.addView(out)
            show()
        }
    }

    private fun newServiceSheet(image: String?) {
        Sheet("Novo serviço").apply {
            body.addView(label("O que rodar"))
            val img = field("ex.: python:3.13-slim").apply { setText(image ?: "") }
            body.addView(img)
            body.addView(chips(listOf("alpine", "python:3.13-slim", "node:22-alpine")) { img.setText(it) })
            body.addView(label("Nome"))
            val name = field("opcional, ex.: site")
            body.addView(name)
            body.addView(label("Comando"))
            val cmd = field("opcional, deixe vazio para o padrão")
            body.addView(cmd)
            var restart = true
            body.addView(toggleRow("Voltar sozinho", "Se cair ou o celular reiniciar", true, dark = false) { restart = it }.apply { setPadding(0, dp(16), 0, dp(6)) })
            val status = text("", 13f, GRAY).apply { setPadding(0, dp(10), 0, 0) }
            body.addView(gap(8))
            body.addView(pill("Criar e ligar", Style.PRIMARY, full = true) {
                val ref = img.text.toString().trim().ifEmpty { "alpine" }
                status.text = "Preparando…"
                bg.execute {
                    val msg = try {
                        if (Engine.findImage(ref) == null) Engine.pull(ref) { p -> runOnUiThread { status.text = friendlyProgress(p) } }
                        val spec = JSONObject().put("Image", ref)
                            .put("HostConfig", JSONObject().put("RestartPolicy", JSONObject().put("Name", if (restart) "always" else "no")))
                        cmd.text.toString().takeIf { it.isNotBlank() }?.let { spec.put("Cmd", JSONArray(listOf("/bin/sh", "-c", it))) }
                        val newId = Engine.create(name.text.toString().trim().ifEmpty { null }, spec).getString("Id")
                        Engine.start(newId)
                        null to "${Engine.container(newId).getString("Name")} está no ar"
                    } catch (e: Exception) { (e.message ?: "erro") to "" }
                    runOnUiThread {
                        if (msg.first != null) status.text = "Não deu certo: ${msg.first}"
                        else { close(); tab = 0; refresh(); toast(msg.second) }
                    }
                }
            })
            body.addView(status)
            show()
        }
    }

    private fun downloadSheet() {
        Sheet("Baixar").apply {
            body.addView(text("Pacotes prontos do Docker Hub, para criar serviços.", 14f, GRAY).apply { setPadding(0, 0, 0, dp(14)) })
            val f = field("ex.: node:22-alpine")
            body.addView(f)
            body.addView(chips(listOf("alpine", "python:3.13-slim", "node:22-alpine", "redis:alpine")) { f.setText(it) })
            val status = text("", 13f, GRAY).apply { setPadding(0, dp(10), 0, 0) }
            body.addView(gap(14))
            body.addView(pill("Baixar", Style.PRIMARY, full = true) {
                val ref = f.text.toString().trim().ifEmpty { return@pill }
                status.text = "Começando…"
                bg.execute {
                    val err = runCatching { Engine.pull(ref) { p -> runOnUiThread { status.text = friendlyProgress(p) } } }.exceptionOrNull()
                    runOnUiThread { if (err != null) status.text = "Não deu certo: ${err.message}" else { close(); tab = 1; refresh(); toast("Pronto para usar") } }
                }
            })
            body.addView(status)
            show()
        }
    }

    private fun imageSheet(i: JSONObject) {
        val name = i.getJSONArray("RepoTags").strings().firstOrNull() ?: i.getString("Id")
        Sheet(friendlyImage(name)).apply {
            body.addView(text("%.0f MB baixados neste celular".format(i.optLong("Size") / 1e6), 14f, GRAY).apply { setPadding(0, 0, 0, dp(18)) })
            body.addView(pill("Criar serviço com este", Style.PRIMARY, full = true) { close(); newServiceSheet(name) })
            body.addView(gap(8))
            var armed = false
            body.addView(pill("Apagar", Style.DANGER, full = true).also { b ->
                b.setOnClickListener {
                    haptic(b)
                    if (!armed) { armed = true; b.text = "Toque de novo para apagar"; return@setOnClickListener }
                    work("Apagando…") { Engine.removeImage(i.getString("Id"), false); "Apagado" }
                    close()
                }
            })
            show()
        }
    }

    private fun connectSheet() {
        val token = VpsService.token(this)
        val lan = VpsService.prefs(this).getBoolean("lan", false)
        val host = if (lan) VpsService.lanIp() ?: "IP-do-celular" else "127.0.0.1"
        Sheet("Conectar o computador").apply {
            body.addView(text("Use o Docker do seu computador para controlar este celular.", 14f, GRAY).apply { setPadding(0, 0, 0, dp(6)) })
            body.addView(label("1. Senha de acesso"))
            body.addView(row(
                text("•••• ${token.takeLast(5)}", 15f, INK, mono = true).apply { layoutParams = weight() },
                pill("Copiar", Style.GHOST) { copy("Senha copiada", token) },
            ))
            body.addView(gap(8))
            body.addView(pill("Copiar configuração do Docker", Style.GHOST, full = true) {
                copy("Configuração copiada", "{ \"HttpHeaders\": { \"X-PocketVPS-Token\": \"$token\" } }")
            })
            body.addView(text("Cole em ~/.docker/config.json no computador.", 12.5f, GRAY).apply { setPadding(0, dp(6), 0, 0) })
            body.addView(label(if (lan) "2. Pelo Wi‑Fi" else "2. Pelo cabo USB"))
            body.addView(text(if (lan) "Use este endereço no computador:" else "No computador, rode o pvtunnel (pasta dist do projeto) e use:", 14f, INK))
            body.addView(gap(8))
            body.addView(mono("DOCKER_HOST=tcp://$host:2375"))
            body.addView(gap(8))
            body.addView(pill("Copiar endereço", Style.GHOST, full = true) { copy("Endereço copiado", "tcp://$host:2375") })
            body.addView(label("3. Teste"))
            body.addView(mono("docker run --rm alpine echo funcionou"))
            show()
        }
    }

    /** Bottom sheet: fundo escurece, cartão sobe de baixo (280ms, ease-out); fecha no fundo, no X ou no voltar. */
    private inner class Sheet(title: String) {
        val backdrop = View(this@MainActivity).apply { setBackgroundColor(0x73000000); alpha = 0f; setOnClickListener { close() } }
        val body = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        val card = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setPadding(dp(24), dp(10), dp(24), dp(28))
            background = GradientDrawable().apply { setColor(PAPER); cornerRadii = floatArrayOf(dp(42).toFloat(), dp(42).toFloat(), dp(42).toFloat(), dp(42).toFloat(), 0f, 0f, 0f, 0f) }
            elevation = dp(16).toFloat()
            addView(View(context).apply { background = rounded(LINE, dp(4).toFloat()) }, LinearLayout.LayoutParams(dp(40), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(16) })
            addView(row(
                text(title, 26f, INK, bold = true).apply { layoutParams = weight(); letterSpacing = -0.015f; maxLines = 2 },
                round(R.drawable.ic_close, dark = false, desc = "Fechar") { close() },
            ).apply { setPadding(0, 0, 0, dp(10)) })
            addView(ScrollView(context).apply { isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER; addView(body) })
        }
        var onClose: (() -> Unit)? = null
        private var closing = false

        fun show() {
            sheet?.close()
            root.addView(backdrop, FrameLayout.LayoutParams(-1, -1))
            root.addView(card, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { topMargin = (resources.displayMetrics.heightPixels * 0.1).toInt() })
            sheet = this
            if (reduceMotion) { backdrop.alpha = 1f; return }
            card.translationY = resources.displayMetrics.heightPixels.toFloat()
            card.post {
                card.translationY = card.height.toFloat()
                card.animate().translationY(0f).setDuration(280).setInterpolator(ease).start()
                backdrop.animate().alpha(1f).setDuration(200).start()
            }
        }

        fun close() {
            if (closing) return
            closing = true
            if (sheet === this) sheet = null
            onClose?.invoke()
            currentFocus?.let { (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(it.windowToken, 0) }
            val done = { root.removeView(card); root.removeView(backdrop) }
            if (reduceMotion) return done()
            card.animate().translationY(card.height.toFloat()).setDuration(200).setInterpolator(PathInterpolator(0.4f, 0f, 1f, 1f)).withEndAction(done).start()
            backdrop.animate().alpha(0f).setDuration(200).start()
        }
    }

    // ---------------- ações ----------------

    private fun work(progress: String, job: () -> String) {
        toast(progress)
        bg.execute {
            val msg = try { job() } catch (e: Exception) { "Não deu certo: ${e.message ?: e}" }
            runOnUiThread { toast(msg); refresh() }
        }
    }

    private fun copy(done: String, value: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("PocketVPS", value)); toast(done)
    }

    private fun askBattery() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) return toast("Já fica ligado com a tela apagada")
        startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
    }

    /** Aviso curto em pílula preta acima do botão +, some sozinho. */
    private fun toast(msg: String) {
        toastView?.let { root.removeView(it) }
        val t = text(msg, 14f, PAPER, bold = true).apply {
            background = rounded(INK, dp(999).toFloat()); setPadding(dp(18), dp(12), dp(18), dp(12)); elevation = dp(12).toFloat()
        }
        toastView = t
        root.addView(t, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(104) })
        if (!reduceMotion) { t.alpha = 0f; t.translationY = dp(8).toFloat(); t.animate().alpha(1f).translationY(0f).setDuration(180).setInterpolator(ease).start() }
        main.postDelayed({
            if (toastView !== t) return@postDelayed
            val gone = { root.removeView(t); if (toastView === t) toastView = null }
            if (reduceMotion) gone() else t.animate().alpha(0f).setDuration(150).withEndAction(gone).start()
        }, 2200)
    }

    // ---------------- texto amigável ----------------

    private fun friendlyImage(ref: String) = ref.removePrefix("docker.io/").removePrefix("library/").removeSuffix(":latest")

    private fun friendlyProgress(p: String): String = when {
        p.startsWith("Resolvendo") -> "Procurando o pacote…"
        p.startsWith("Layer") && p.contains("já existe") -> "Usando o que já foi baixado…"
        p.startsWith("Layer") -> "Baixando " + p.substringAfter(": ").replace("/", " de ")
        p.startsWith("Imagem pronta") -> "Baixado"
        else -> p
    }

    private fun lastExit(c: JSONObject): String {
        val s = c.getJSONObject("State")
        return when {
            s.optString("Status") == "created" -> "Ainda não foi ligado"
            s.optInt("ExitCode") == 0 -> "Parou ${ptAgo(s.optString("FinishedAt"))}"
            else -> "Parou com erro ${ptAgo(s.optString("FinishedAt"))}"
        }
    }

    private fun ptAgo(iso: String): String {
        val t = epoch(iso); if (t <= 0) return ""
        val s = (System.currentTimeMillis() / 1000 - t).coerceAtLeast(0)
        return when { s < 60 -> "agora"; s < 3600 -> "há ${s / 60} min"; s < 86400 -> "há ${s / 3600} h"; else -> "há ${s / 86400} dias" }
    }

    // ---------------- kit de componentes ----------------

    private enum class Style { PRIMARY, LIGHT, GHOST, DARK_GHOST, DANGER }
    private enum class BadgeStyle { ON, OFF, BAD }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun weight() = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    private fun gap(h: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp(h)) }
    private fun rounded(color: Int, r: Float) = GradientDrawable().apply { setColor(color); cornerRadius = r }

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false, serif: Boolean = false, mono: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); includeFontPadding = false; setLineSpacing(0f, 1.15f)
        typeface = when {
            serif -> Typeface.create(Typeface.SERIF, Typeface.BOLD)
            mono -> Typeface.MONOSPACE
            bold -> Typeface.create("sans-serif-medium", Typeface.BOLD)
            else -> Typeface.create("sans-serif", Typeface.NORMAL)
        }
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun label(s: String) = text(s, 13f, GRAY).apply { setPadding(0, dp(20), 0, dp(8)) }

    private fun mono(s: String) = text(s, 12.5f, INK, mono = true).apply {
        background = rounded(SOFT, dp(16).toFloat()); setPadding(dp(14), dp(12), dp(14), dp(12)); setTextIsSelectable(true)
        layoutParams = LinearLayout.LayoutParams(-1, -2)
    }

    private fun card(build: LinearLayout.() -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(18), dp(20), dp(18))
        background = rounded(PAPER, dp(30).toFloat())
        elevation = dp(2).toFloat()
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }
        pressable(this, 0.985f)
        build()
    }

    private fun empty(title: String, hint: String) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(16), dp(36), dp(16), dp(24))
        addView(text(title, 20f, INK, serif = true).apply { gravity = Gravity.CENTER })
        addView(text(hint, 14f, GRAY).apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, 0) })
    }

    private fun badge(s: String, style: BadgeStyle) = text(s, 12.5f, when (style) { BadgeStyle.ON -> PAPER; BadgeStyle.OFF -> GRAY; BadgeStyle.BAD -> DANGER }, bold = true).apply {
        background = rounded(when (style) { BadgeStyle.ON -> INK; BadgeStyle.OFF -> SOFT; BadgeStyle.BAD -> DANGER_SOFT }, dp(999).toFloat())
        setPadding(dp(12), dp(6), dp(12), dp(6))
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) }
    }

    private fun pill(label: String, style: Style, full: Boolean = false, onClick: (() -> Unit)? = null) = text(label, 15f, when (style) {
        Style.PRIMARY, Style.DARK_GHOST -> PAPER; Style.DANGER -> DANGER; else -> INK
    }, bold = true).apply {
        gravity = Gravity.CENTER; minHeight = dp(48); setPadding(dp(18), dp(12), dp(18), dp(12))
        background = rounded(when (style) { Style.PRIMARY -> INK; Style.LIGHT -> PAPER; Style.GHOST -> SOFT; Style.DARK_GHOST -> 0xFF2A2A2A.toInt(); Style.DANGER -> DANGER_SOFT }, dp(999).toFloat())
        if (full) layoutParams = LinearLayout.LayoutParams(-1, -2)
        pressable(this, 0.96f)
        if (onClick != null) setOnClickListener { haptic(this); onClick() }
    }

    private fun round(icon: Int, dark: Boolean, desc: String, onClick: () -> Unit) = ImageView(this).apply {
        setImageResource(icon); setColorFilter(if (dark) PAPER else INK)
        scaleType = ImageView.ScaleType.CENTER_INSIDE; setPadding(dp(11), dp(11), dp(11), dp(11)); contentDescription = desc
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (dark) INK else SOFT) }
        if (dark) elevation = dp(6).toFloat()
        layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        pressable(this, 0.9f)
        setOnClickListener { haptic(this); onClick() }
    }

    private fun field(hint: String) = EditText(this).apply {
        this.hint = hint; setHintTextColor(GRAY); setTextColor(INK); textSize = 15f; isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        background = rounded(SOFT, dp(16).toFloat()); setPadding(dp(16), dp(14), dp(16), dp(14)); minHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(-1, -2)
    }

    private fun chips(options: List<String>, onPick: (String) -> Unit) = HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER
        addView(LinearLayout(context).apply {
            setPadding(0, dp(10), 0, 0)
            options.forEach { o ->
                addView(text(o, 13.5f, INK, bold = true).apply {
                    background = GradientDrawable().apply { setColor(PAPER); cornerRadius = dp(999).toFloat(); setStroke(dp(1), LINE) }
                    setPadding(dp(14), dp(10), dp(14), dp(10)); minHeight = dp(44); gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) }
                    pressable(this, 0.95f)
                    setOnClickListener { haptic(this); onPick(o) }
                })
            }
        })
    }

    /** Linha inteira é o alvo de toque (≥ 44dp); o interruptor segue o desenho do Notes. */
    private fun toggleRow(title: String, hint: String, initial: Boolean, dark: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
        var on = initial
        val knob = View(this).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL } }
        val track = FrameLayout(this).apply { addView(knob, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER_VERTICAL).apply { marginStart = dp(3) }) }
        fun paint(animate: Boolean) {
            track.background = rounded(if (dark) 0xFF3A3A3A.toInt() else if (on) INK else 0xFFD4D4D4.toInt(), dp(999).toFloat())
            (knob.background as GradientDrawable).setColor(if (dark) (if (on) PAPER else 0xFF8A8A8A.toInt()) else PAPER)
            val x = if (on) dp(20).toFloat() else 0f
            if (animate && !reduceMotion) knob.animate().translationX(x).setDuration(160).setInterpolator(ease).start() else knob.translationX = x
        }
        paint(false)
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(52)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL; layoutParams = weight()
                addView(text(title, 15f, if (dark) PAPER else INK, bold = true))
                addView(text(hint, 12.5f, if (dark) WHITE_DIM else GRAY))
            })
            addView(track, LinearLayout.LayoutParams(dp(46), dp(26)))
            contentDescription = title
            setOnClickListener { on = !on; haptic(this); paint(true); onChange(on) }
        }
    }

    /** Containers não recortam filhos: senão a sombra (elevation) sai quadrada no limite do pai. */
    private fun <T : ViewGroup> T.noClip(): T = apply { clipChildren = false; clipToPadding = false }

    private fun row(vararg views: View) = LinearLayout(this).noClip().apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        views.forEach { addView(it) }
    }

    /** Afunda levemente enquanto o dedo está em cima (120ms) e volta ao soltar (150ms). Só transform. */
    @SuppressLint("ClickableViewAccessibility")
    private fun pressable(v: View, scale: Float) {
        v.isClickable = true
        v.setOnTouchListener { view, e ->
            if (reduceMotion) return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> view.animate().scaleX(scale).scaleY(scale).setDuration(120).setInterpolator(ease).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.animate().scaleX(1f).scaleY(1f).setDuration(150).setInterpolator(ease).start()
            }
            false
        }
    }

    private fun haptic(v: View) { v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY) }

    /** Entrada da tela: filhos sobem 26dp e aparecem em sequência curta (340ms, 30ms entre cada). */
    private fun enter(group: ViewGroup) {
        if (reduceMotion) return
        for (i in 0 until group.childCount) {
            val v = group.getChildAt(i)
            v.alpha = 0f; v.translationY = dp(26).toFloat()
            v.animate().alpha(1f).translationY(0f).setStartDelay(30L * i).setDuration(340).setInterpolator(ease).start()
        }
    }

    companion object {
        val INK = Color.parseColor("#0f0f0f")
        val PAPER = Color.parseColor("#ffffff")
        val BG = Color.parseColor("#ececec")
        val GRAY = Color.parseColor("#6b6b6b") // Notes usa #9b9b9b; escurecido para contraste AA (≈5:1 no branco)
        val LINE = Color.parseColor("#e2e2e2")
        val SOFT = Color.parseColor("#f2f2f2")
        val WHITE_DIM = Color.parseColor("#a6ffffff")
        val DANGER = Color.parseColor("#c23a3a")
        val DANGER_SOFT = Color.parseColor("#fbecec")
    }
}
