package com.senati.streamflix;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.text.Normalizer;
import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@RestController
@CrossOrigin(origins = "*")
@RequestMapping("/api/ia")
public class StreamFlixController {

    @Value("${supabase.url}")
    private String supabaseUrl;

    @Value("${supabase.key}")
    private String supabaseKey;

    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper mapper = new ObjectMapper();

    // Solo diagnóstico (ver /api/ia/estado)
    private volatile String ultimoOrigen = "sin consultas todavía";
    private volatile String ultimoError = "";

    public static class Pelicula {
        public int id;
        public String titulo;
        public String genero;
        public double calificacion;
        public String youtubeId;
        public String portadaUrl;
        public boolean esVip;
        public int anio;
        public String pais = "";
        public String director = "";
        public String sinopsis = "";
        public String estreno = "";

        @JsonIgnore
        public List<Pelicula> relacionadas = new ArrayList<>();

        public Pelicula(int id, String titulo, String genero, double calificacion, String youtubeId, String portadaUrl, boolean esVip) {
            this.id = id;
            this.titulo = titulo;
            this.genero = genero;
            this.calificacion = calificacion;
            this.youtubeId = youtubeId;
            this.portadaUrl = portadaUrl;
            this.esVip = esVip;
        }
    }

    // Posición del género en la lista de favoritos del usuario (0 = el más buscado); -1 si no es favorito
    private int posFavorito(String favs, String genero) {
        if (favs == null || favs.isBlank() || genero == null) return -1;
        String[] l = favs.split(",");
        for (int i = 0; i < l.length; i++) if (l[i].trim().equalsIgnoreCase(genero)) return i;
        return -1;
    }

    // Árbol de Decisión (Requisito SENATI): búsqueda, VIP, género favorito y calificación
    private boolean evaluarArbolDecision(String generoFav, boolean esPremium, String busqueda, Pelicula p) {
        if (busqueda != null && !busqueda.isBlank()) {
            return p.titulo.toLowerCase().contains(busqueda.toLowerCase()) ||
                   p.genero.toLowerCase().contains(busqueda.toLowerCase());
        }
        if (p.esVip && !esPremium && p.calificacion < 8.5) return false;
        if (posFavorito(generoFav, p.genero) >= 0) return p.calificacion >= 7.5;
        return p.calificacion >= 8.0;
    }

    // Función Recursiva (Requisito SENATI): recorre el árbol de películas relacionadas
    private void recomendarRecursivo(Pelicula actual, String generoFav, boolean esPremium, String busqueda, Set<Integer> visitados, List<Pelicula> resultado) {
        if (actual == null || visitados.contains(actual.id)) return;
        visitados.add(actual.id);
        if (evaluarArbolDecision(generoFav, esPremium, busqueda, actual)) resultado.add(actual);
        for (Pelicula hija : actual.relacionadas) {
            recomendarRecursivo(hija, generoFav, esPremium, busqueda, visitados, resultado);
        }
    }

    // Puntaje personalizado: calificación + bonus por género favorito + desempate distinto para cada usuario
    private double puntaje(Pelicula p, String favs, String usuario) {
        double pts = p.calificacion;
        int pos = posFavorito(favs, p.genero);
        if (pos >= 0) pts += 3 - Math.min(pos, 2);
        pts += (Math.abs((usuario + "-" + p.id).hashCode()) % 100) / 100.0;
        return pts;
    }

    // La primera película de la lista es el tráiler destacado de ESE usuario
    @GetMapping("/recomendar")
    public ResponseEntity<List<Pelicula>> obtenerRecomendaciones(
            @RequestParam(defaultValue = "") String genero,
            @RequestParam(defaultValue = "false") boolean premium,
            @RequestParam(defaultValue = "") String busqueda,
            @RequestParam(defaultValue = "") String usuario) {

        Map<Integer, Pelicula> catalogo = cargarCatalogo();

        Set<Integer> referenciadas = new HashSet<>();
        for (Pelicula p : catalogo.values()) for (Pelicula rel : p.relacionadas) referenciadas.add(rel.id);

        List<Pelicula> orden = new ArrayList<>();
        for (Pelicula p : catalogo.values()) if (!referenciadas.contains(p.id)) orden.add(p);
        for (Pelicula p : catalogo.values()) if (referenciadas.contains(p.id)) orden.add(p);

        List<Pelicula> recomendaciones = new ArrayList<>();
        Set<Integer> visitados = new HashSet<>();
        for (Pelicula raiz : orden) recomendarRecursivo(raiz, genero, premium, busqueda, visitados, recomendaciones);

        recomendaciones.sort((a, b) -> Double.compare(puntaje(b, genero, usuario), puntaje(a, genero, usuario)));
        return ResponseEntity.ok().header("X-Catalogo-Origen", ultimoOrigen).body(recomendaciones);
    }

    // Próximos estrenos (máx. 3) ordenados con el mismo puntaje personalizado
    @GetMapping("/estrenos")
    public List<Pelicula> estrenos(@RequestParam(defaultValue = "") String genero,
                                   @RequestParam(defaultValue = "") String usuario) {
        List<Pelicula> l = new ArrayList<>();
        try {
            for (JsonNode n : leer("estrenos?select=*&order=fecha_estreno")) l.add(mapear(n));
        } catch (Exception e) {
            System.err.println("[StreamFlix] Estrenos de respaldo: " + e.getMessage());
        }
        if (l.isEmpty()) l = estrenosRespaldo();
        l.sort((a, b) -> Double.compare(puntaje(b, genero, usuario), puntaje(a, genero, usuario)));
        return l.size() > 3 ? new ArrayList<>(l.subList(0, 3)) : l;
    }

    @GetMapping("/estado")
    public Map<String, Object> estado() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("origenUltimoCatalogo", ultimoOrigen);
        m.put("ultimoError", ultimoError.isEmpty() ? null : ultimoError);
        m.put("supabaseUrl", supabaseUrl);
        return m;
    }

    // =====================================================================
    //  ASISTENTE IA NEGOCIO  ->  POST /api/ia/chat
    //  Motor de análisis de intención: lee la pregunta libre, detecta uno o
    //  varios temas y responde con cálculos reales sobre las métricas recibidas.
    // =====================================================================

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ChatReq {
        public String pregunta = "";
        public int totalUsuarios;
        public int usuariosVip;
        public double ingresosTotales;
        public String generoTop = "";
        public int totalPeliculas;
        public double promedioEstrellas;
        // Métricas opcionales (si no llegan, se calculan con lo básico)
        public int clientesPersonal;
        public int clientesPro;
        public int clientesPlus;
        public int totalVisualizaciones;
        public int totalFeedback;
        public Map<String, Integer> generosCatalogo = new HashMap<>();
        public Map<String, Integer> vistasPorGenero = new HashMap<>();
        public Map<String, Integer> vistasVip = new HashMap<>();
    }

    private static final double P_PERSONAL = 19.90, P_PRO = 29.90, P_PLUS = 39.90;
    private static final List<String> GENEROS_BASE = List.of("Fantasía", "Aventura", "Ciencia Ficción", "Acción", "Comedia");
    private static final Map<String, String> TITULOS_LISTOS = Map.of(
            "comedia", "Big Buck Bunny",
            "ciencia ficcion", "Elephants Dream",
            "accion", "Hero y Agent 327");
    private static final Pattern PLAN_RE = Pattern.compile("\\b(pro|plus|personal|4k)\\b");
    private static final Pattern NUM_RE = Pattern.compile("(\\d+(?:[.,]\\d+)?)");

    @PostMapping("/chat")
    public Map<String, Object> chat(@RequestBody ChatReq r) {
        if (r.generosCatalogo == null) r.generosCatalogo = new HashMap<>();
        if (r.vistasPorGenero == null) r.vistasPorGenero = new HashMap<>();
        if (r.vistasVip == null) r.vistasVip = new HashMap<>();
        String q = norm(r.pregunta);
        M m = calc(r);

        Set<String> in = detectarIntenciones(q);
        boolean abierta = in.isEmpty();
        boolean saludo = tiene(q, "hola", "buenas", "buen dia", "buenos dias") && q.length() < 30;
        if (abierta) in.add("DIAGNOSTICO");

        StringBuilder b = new StringBuilder();
        if (saludo) b.append("¡Hola! Soy tu asistente de negocio. Esto es lo que veo hoy en StreamFlix:\n\n");
        else if (abierta && !q.isBlank())
            b.append("Tu pregunta es general, así que te preparé un diagnóstico completo con los datos de hoy:\n\n");

        String[] orden = {"DIAGNOSTICO", "INGRESOS", "PLANES", "CLIENTES", "PELICULAS", "GENEROS", "FEEDBACK", "PRECIOS", "VENTAS"};
        boolean primero = true;
        for (String k : orden) {
            if (!in.contains(k)) continue;
            if (!primero) b.append("\n");
            primero = false;
            switch (k) {
                case "DIAGNOSTICO" -> secDiagnostico(b, r, m);
                case "INGRESOS" -> secIngresos(b, r, m, q);
                case "PLANES" -> secPlanes(b, m);
                case "CLIENTES" -> secClientes(b, r, m);
                case "PELICULAS" -> secPeliculas(b, r, m);
                case "GENEROS" -> secGeneros(b, r, m);
                case "FEEDBACK" -> secFeedback(b, r);
                case "PRECIOS" -> secPrecios(b, m, q);
                case "VENTAS" -> secVentas(b, m);
                default -> { }
            }
        }
        if (abierta) {
            b.append("\nPuedes preguntarme, por ejemplo: «¿cuántos clientes necesito para ganar S/ 1000?», «¿qué pasa si subo el plan Pro a 34.90?», «¿qué género me falta?» o «¿cómo vendo más Plus 4K?».");
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("respuesta", b.toString().trim());
        out.put("intenciones", in);
        out.put("publicar", in.contains("PELICULAS") || in.contains("GENEROS") || in.contains("DIAGNOSTICO"));
        return out;
    }

    // ---------- Detección de intención ----------
    private Set<String> detectarIntenciones(String q) {
        Set<String> s = new LinkedHashSet<>();
        if (q.isBlank()) return s;
        if (tiene(q, "diagnostic", "resumen", "estado", "como va", "como esta", "negocio", "general", "analisis", "reporte", "balance")) s.add("DIAGNOSTICO");
        if (tiene(q, "ingres", "ganan", "gano", "dinero", "factur", "recaud", "utilidad", "mensual", "anual", "cuanto", "meta", "necesito")) s.add("INGRESOS");
        if (PLAN_RE.matcher(q).find() || tiene(q, "plan", "suscrip", "rentab")) s.add("PLANES");
        if (tiene(q, "cliente", "usuario", "vip", "premium", "suscriptor", "conversion", "fideliz", "retener", "churn")) s.add("CLIENTES");
        if (tiene(q, "pelicula", "catalogo", "titulo", "subir", "publicar", "contenido", "mas vist", "video", "corto", "estreno", "serie")) s.add("PELICULAS");
        if (tiene(q, "genero", "categoria", "falta", "faltan", "demanda")) s.add("GENEROS");
        if (tiene(q, "feedback", "calific", "estrella", "opini", "satisf", "queja", "resena", "comentario", "valoracion", "puntaje")) s.add("FEEDBACK");
        if (tiene(q, "precio", "cobr", "tarifa", "descuento", "promo", "abarat", "costo", "cuesta")) s.add("PRECIOS");
        if (tiene(q, "vender", "venta", "estrategia", "crecer", "aument", "captar", "convert", "marketing", "upsell", "mejorar plan", "atraer", "publicidad")) s.add("VENTAS");
        // Si pide "subir/mejorar" por plan Plus sin otra intención clara, es una pregunta de ventas
        if (s.contains("PLANES") && tiene(q, "plus", "4k") && tiene(q, "vender", "mas", "como", "estrategia")) s.add("VENTAS");
        // "plan más rentable" no necesita además la sección de ingresos genérica
        if (s.contains("PLANES") && s.contains("INGRESOS") && tiene(q, "rentab")) s.remove("INGRESOS");
        return s;
    }

    // ---------- Métricas derivadas ----------
    private static class M {
        int total, vip, libres, cPer, cPro, cPlus, totalVistas, topVistas;
        double ingreso, arpu, conv, iPer, iPro, iPlus;
        String topGen = "";
        List<String> huecos = new ArrayList<>();
    }

    private M calc(ChatReq r) {
        M m = new M();
        m.total = Math.max(r.totalUsuarios, 0);
        m.vip = Math.max(r.usuariosVip, 0);
        m.libres = Math.max(m.total - m.vip, 0);
        m.cPer = Math.max(r.clientesPersonal, 0);
        m.cPro = Math.max(r.clientesPro, 0);
        m.cPlus = Math.max(r.clientesPlus, 0);
        m.iPer = m.cPer * P_PERSONAL;
        m.iPro = m.cPro * P_PRO;
        m.iPlus = m.cPlus * P_PLUS;
        double porPlanes = m.iPer + m.iPro + m.iPlus;
        m.ingreso = r.ingresosTotales > 0 ? r.ingresosTotales : porPlanes;
        m.arpu = m.vip > 0 ? m.ingreso / m.vip : 0;
        m.conv = m.total > 0 ? m.vip * 100.0 / m.total : 0;
        int sumV = 0;
        for (int v : r.vistasPorGenero.values()) sumV += v;
        m.totalVistas = r.totalVisualizaciones > 0 ? r.totalVisualizaciones : sumV;
        m.topGen = r.generoTop == null ? "" : r.generoTop.trim();
        if (m.topGen.isEmpty()) {
            int best = -1;
            for (Map.Entry<String, Integer> e : r.vistasPorGenero.entrySet())
                if (e.getValue() > best && !norm(e.getKey()).equals("otro")) { best = e.getValue(); m.topGen = e.getKey(); }
        }
        m.topVistas = cnt(r.vistasPorGenero, m.topGen);
        for (String g : GENEROS_BASE) if (cnt(r.generosCatalogo, g) == 0) m.huecos.add(g);
        return m;
    }

    // Géneros ordenados por demanda (vistas + vistas VIP) dividida entre oferta de títulos
    private List<Map.Entry<String, Double>> rankingGeneros(ChatReq r) {
        Map<String, String> unicos = new LinkedHashMap<>();
        for (String g : GENEROS_BASE) unicos.putIfAbsent(norm(g), g);
        for (String g : r.generosCatalogo.keySet()) unicos.putIfAbsent(norm(g), g);
        for (String g : r.vistasPorGenero.keySet()) unicos.putIfAbsent(norm(g), g);
        unicos.remove("otro");
        List<Map.Entry<String, Double>> l = new ArrayList<>();
        for (String g : unicos.values()) {
            double demanda = cnt(r.vistasPorGenero, g) + cnt(r.vistasVip, g);
            double oferta = cnt(r.generosCatalogo, g);
            l.add(Map.entry(g, demanda / (oferta + 1)));
        }
        l.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
        return l;
    }

    // ---------- Secciones de respuesta ----------
    private void secDiagnostico(StringBuilder b, ChatReq r, M m) {
        b.append("📊 **Diagnóstico de StreamFlix**\n");
        b.append("• Usuarios: ").append(m.total).append(" (").append(m.vip).append(" VIP y ").append(m.libres)
                .append(" sin plan) → conversión ").append(pct(m.conv)).append("\n");
        b.append("• Ingreso mensual: ").append(soles(m.ingreso)).append(" · proyección anual ").append(soles(m.ingreso * 12)).append("\n");
        b.append("• Catálogo: ").append(r.totalPeliculas).append(" títulos y ").append(m.totalVistas).append(" visualizaciones");
        if (!m.topGen.isBlank() && m.totalVistas > 0)
            b.append(" · género líder: **").append(m.topGen).append("** (").append(pct(m.topVistas * 100.0 / m.totalVistas)).append(" de las vistas)");
        b.append("\n");
        if (r.totalFeedback > 0 || r.promedioEstrellas > 0)
            b.append("• Satisfacción: ").append(String.format(Locale.US, "%.1f", r.promedioEstrellas)).append("/5 (").append(r.totalFeedback).append(" opiniones)\n");
        else b.append("• Satisfacción: aún sin opiniones registradas\n");

        List<String> pri = new ArrayList<>();
        if (m.vip == 0)
            pri.add("Conseguir tus primeros clientes VIP: ofrece una prueba del Plan Pro; 10 clientes Pro ya serían " + soles(10 * P_PRO) + " al mes.");
        else if (m.conv < 10)
            pri.add("Subir la conversión (hoy " + pct(m.conv) + "): si convirtieras al 10% de tus usuarios sin plan ganarías unos " + soles(Math.max(1, Math.round(m.libres * 0.10)) * Math.max(m.arpu, P_PRO)) + " más al mes.");
        if (m.vip > 0 && m.cPlus == 0)
            pri.add("Nadie compra Plus 4K todavía: cada cliente que suba de Pro a Plus te suma " + soles(P_PLUS - P_PRO) + " al mes.");
        if (r.totalFeedback == 0) pri.add("Pedir opiniones: sin feedback no sabes qué corregir.");
        else if (r.promedioEstrellas < 4) pri.add("Mejorar la satisfacción (" + String.format(Locale.US, "%.1f", r.promedioEstrellas) + "/5): revisa las quejas del panel.");
        if (!m.huecos.isEmpty()) pri.add("Cubrir géneros sin títulos: " + String.join(", ", m.huecos) + ".");
        if (!pri.isEmpty()) {
            b.append("\n🎯 **Prioridades sugeridas**\n");
            for (int i = 0; i < Math.min(pri.size(), 4); i++) b.append("• ").append(pri.get(i)).append("\n");
        }
    }

    private void secIngresos(StringBuilder b, ChatReq r, M m, String q) {
        b.append("💰 **Ingresos**\n");
        if (m.vip == 0) {
            b.append("• Hoy no hay clientes con plan activo, por lo que el ingreso mensual es ").append(soles(0)).append(".\n");
            b.append("• Meta inicial: 10 clientes Pro = ").append(soles(10 * P_PRO)).append("/mes (").append(soles(10 * P_PRO * 12)).append("/año).\n");
        } else {
            b.append("• Ingreso mensual recurrente: **").append(soles(m.ingreso)).append("** con ").append(m.vip).append(" clientes VIP.\n");
            b.append("• Proyección anual si se mantiene: ").append(soles(m.ingreso * 12)).append(".\n");
            b.append("• Ticket promedio por cliente (ARPU): ").append(soles(m.arpu)).append(".\n");
        }
        Double meta = numero(q, 50);
        if (meta != null && tiene(q, "necesito", "cuantos", "meta", "llegar", "para ganar", "quiero ganar")) {
            double ticket = m.arpu > 0 ? m.arpu : P_PRO;
            long n = (long) Math.ceil(meta / ticket);
            b.append("• Para llegar a ").append(soles(meta)).append("/mes necesitas ≈ **").append(n).append(" clientes** con tu ticket de ").append(soles(ticket));
            if (m.vip > 0) b.append(" (te faltan ").append(Math.max(n - m.vip, 0)).append(")");
            b.append(". Solo con Plus 4K serían ").append((long) Math.ceil(meta / P_PLUS)).append(".\n");
        }
        if (m.libres > 0) {
            double extra = Math.max(1, Math.round(m.libres * 0.10)) * P_PRO;
            b.append("• Potencial: si el 10% de tus ").append(m.libres).append(" usuarios sin plan contrata Pro, sumas ").append(soles(extra)).append("/mes.\n");
        }
    }

    private void secPlanes(StringBuilder b, M m) {
        b.append("📦 **Planes**\n");
        double tot = m.iPer + m.iPro + m.iPlus;
        if (m.cPer + m.cPro + m.cPlus == 0) {
            b.append("• Aún no hay clientes asignados a un plan (o no se pudo leer el detalle por plan).\n");
            b.append("• Precios actuales: Personal ").append(soles(P_PERSONAL)).append(" · Pro ").append(soles(P_PRO)).append(" · Plus 4K ").append(soles(P_PLUS)).append(".\n");
            b.append("• Por cliente, Plus 4K deja ").append(soles(P_PLUS - P_PERSONAL)).append(" más que Personal y ").append(soles(P_PLUS - P_PRO)).append(" más que Pro.\n");
            return;
        }
        String[] nom = {"Personal", "Pro", "Plus 4K"};
        int[] c = {m.cPer, m.cPro, m.cPlus};
        double[] ing = {m.iPer, m.iPro, m.iPlus};
        int mejor = 0;
        for (int i = 0; i < 3; i++) {
            b.append("• ").append(nom[i]).append(": ").append(c[i]).append(" cliente(s) → ").append(soles(ing[i]));
            if (tot > 0) b.append(" (").append(pct(ing[i] * 100 / tot)).append(" del ingreso)");
            b.append("\n");
            if (ing[i] > ing[mejor]) mejor = i;
        }
        b.append("• Plan que más aporta hoy: **").append(nom[mejor]).append("**.\n");
        b.append("• Plan más rentable por cliente: **Plus 4K** (").append(soles(P_PLUS)).append(").\n");
        if (m.cPer > 0) b.append("• Si tus ").append(m.cPer).append(" clientes Personal subieran a Plus 4K ganarías +").append(soles(m.cPer * (P_PLUS - P_PERSONAL))).append("/mes.\n");
        if (m.cPro > 0) b.append("• Si tus ").append(m.cPro).append(" clientes Pro subieran a Plus 4K ganarías +").append(soles(m.cPro * (P_PLUS - P_PRO))).append("/mes.\n");
        for (int i = 0; i < 3; i++) if (c[i] == 0) b.append("• Nadie contrata ").append(nom[i]).append(": revisa si su propuesta de valor es clara.\n");
    }

    private void secClientes(StringBuilder b, ChatReq r, M m) {
        b.append("👥 **Clientes**\n");
        b.append("• ").append(m.total).append(" usuarios registrados: ").append(m.vip).append(" VIP y ").append(m.libres).append(" sin plan (conversión ").append(pct(m.conv)).append(").\n");
        if (m.vip > 0) {
            b.append("• Cada cliente VIP aporta en promedio ").append(soles(m.arpu)).append("/mes; perder uno cuesta ").append(soles(m.arpu * 12)).append(" al año.\n");
            Map.Entry<String, Integer> topVip = maxEntrada(r.vistasVip);
            if (topVip != null) b.append("• Los VIP ven sobre todo **").append(topVip.getKey()).append("** (").append(topVip.getValue()).append(" vistas).\n");
        }
        if (m.libres > 0) b.append("• Oportunidad: ").append(m.libres).append(" usuarios aún no pagan; el aviso de mejora al usar Watch Party, Mando o 4K es tu mejor momento para convertirlos.\n");
        b.append("• Para retener: pide feedback después de cada película y avisa los estrenos de sus géneros favoritos.\n");
    }

    private void secPeliculas(StringBuilder b, ChatReq r, M m) {
        b.append("🎬 **Películas y contenido**\n");
        b.append("• Catálogo: ").append(r.totalPeliculas).append(" títulos y ").append(m.totalVistas).append(" visualizaciones");
        if (r.totalPeliculas > 0 && m.totalVistas > 0)
            b.append(" (≈ ").append(String.format(Locale.US, "%.1f", (double) m.totalVistas / r.totalPeliculas)).append(" vistas por título)");
        b.append(".\n");
        if (!m.topGen.isBlank()) b.append("• Lo más visto por género: **").append(m.topGen).append("** (").append(m.topVistas).append(" vistas).\n");
        List<Map.Entry<String, Double>> rk = rankingGeneros(r);
        b.append("• Qué subir ahora (mayor demanda por título disponible):\n");
        int n = 0;
        for (Map.Entry<String, Double> e : rk) {
            if (n >= 3) break;
            String g = e.getKey();
            String listo = TITULOS_LISTOS.get(norm(g));
            b.append("   – **").append(g).append("**: ").append(cnt(r.vistasPorGenero, g)).append(" vistas, ").append(cnt(r.generosCatalogo, g)).append(" título(s)");
            if (listo != null) b.append(" → listo para publicar: ").append(listo);
            b.append("\n");
            n++;
        }
        if (n == 0) b.append("   – Aún no hay datos de vistas; empieza publicando 1 título por género.\n");
        b.append("• Abajo tienes las sugerencias de Blender Studio que aún no publicaste, con botón de 1 clic.\n");
    }

    private void secGeneros(StringBuilder b, ChatReq r, M m) {
        b.append("🧩 **Géneros**\n");
        if (m.huecos.isEmpty()) b.append("• Todos los géneros base (Fantasía, Aventura, Ciencia Ficción, Acción, Comedia) tienen al menos 1 título.\n");
        else b.append("• Géneros sin ningún título: **").append(String.join(", ", m.huecos)).append("**. Los usuarios que los elijan al registrarse verán su sección vacía.\n");
        List<Map.Entry<String, Double>> rk = rankingGeneros(r);
        if (!rk.isEmpty()) {
            Map.Entry<String, Double> t = rk.get(0);
            b.append("• Mayor desbalance demanda/oferta: **").append(t.getKey()).append("** (").append(cnt(r.vistasPorGenero, t.getKey())).append(" vistas frente a ")
                    .append(cnt(r.generosCatalogo, t.getKey())).append(" título(s)).\n");
        }
        if (!m.topGen.isBlank()) b.append("• Género más pedido por los clientes: **").append(m.topGen).append("**.\n");
    }

    private void secFeedback(StringBuilder b, ChatReq r) {
        b.append("⭐ **Feedback y calificaciones**\n");
        if (r.totalFeedback == 0 && r.promedioEstrellas <= 0) {
            b.append("• Todavía no hay opiniones. Invita a tus clientes a usar «Enviar Feedback / Calificar» al terminar una película.\n");
            return;
        }
        double p = r.promedioEstrellas;
        String nivel = p >= 4.5 ? "excelente" : p >= 4 ? "buena" : p >= 3 ? "regular" : "crítica";
        b.append("• Promedio: **").append(String.format(Locale.US, "%.1f", p)).append("/5** en ").append(r.totalFeedback).append(" opinión(es): situación ").append(nivel).append(".\n");
        if (p >= 4.5) b.append("• Aprovecha: pide reseñas públicas y casos de éxito para atraer nuevos clientes.\n");
        else if (p >= 4) b.append("• Vas bien; revisa las opiniones de 1–3 estrellas para encontrar qué falta para llegar a 4.5.\n");
        else b.append("• Prioridad: lee las quejas en «Mejores Clientes y Feedback» y corrige lo más repetido antes de invertir en promoción.\n");
    }

    private void secPrecios(StringBuilder b, M m, String q) {
        b.append("🏷️ **Precios**\n");
        double[] actual = {P_PERSONAL, P_PRO, P_PLUS};
        String[] nom = {"Personal", "Pro", "Plus 4K"};
        int[] cl = {m.cPer, m.cPro, m.cPlus};
        Matcher pm = PLAN_RE.matcher(q);
        int idx = -1;
        if (pm.find()) idx = pm.group(1).equals("personal") ? 0 : pm.group(1).equals("pro") ? 1 : 2;
        Double nuevo = numero(q, 5);
        if (nuevo != null && idx >= 0) {
            double old = actual[idx];
            b.append("• Escenario: ").append(nom[idx]).append(" de ").append(soles(old)).append(" a ").append(soles(nuevo)).append(".\n");
            if (cl[idx] == 0) b.append("• Hoy no tiene clientes, así que el cambio no mueve tu ingreso actual; defínelo según el valor que ofrece frente a los otros planes.\n");
            else if (nuevo > old) {
                double ganancia = cl[idx] * (nuevo - old);
                double perdidaMax = (1 - old / nuevo) * 100;
                b.append("• Con tus ").append(cl[idx]).append(" clientes: +").append(soles(ganancia)).append("/mes si ninguno se va.\n");
                b.append("• Punto de equilibrio: te conviene mientras pierdas menos del **").append(pct(perdidaMax)).append("** de esos clientes.\n");
            } else {
                long necesarios = (long) Math.ceil(cl[idx] * old / nuevo);
                b.append("• Perderías ").append(soles(cl[idx] * (old - nuevo))).append("/mes al inicio; para recuperarlo necesitas pasar de ").append(cl[idx]).append(" a ").append(necesarios).append(" clientes en ese plan.\n");
            }
        } else {
            b.append("• Precios actuales: Personal ").append(soles(P_PERSONAL)).append(" · Pro ").append(soles(P_PRO)).append(" · Plus 4K ").append(soles(P_PLUS)).append(" (escalones de ≈ S/ 10).\n");
            for (int i = 0; i < 3; i++) {
                if (cl[i] == 0) continue;
                double nuevoP = actual[i] + 5;
                b.append("• Subir ").append(nom[i]).append(" S/ 5 → +").append(soles(cl[i] * 5)).append("/mes; conviene si pierdes menos del ").append(pct((1 - actual[i] / nuevoP) * 100)).append(" de sus clientes.\n");
            }
            b.append("• Alternativa a bajar precios: promoción del primer mes o prueba de 7 días, que no daña el precio de lista.\n");
            b.append("• Tip: escríbeme el escenario, p. ej. «¿qué pasa si subo Pro a 34.90?», y lo calculo con tus clientes reales.\n");
        }
    }

    private void secVentas(StringBuilder b, M m) {
        b.append("🚀 **Estrategias para vender más (sobre todo Plus 4K)**\n");
        b.append("• Aprovecha los bloqueos: quien intenta usar Mando, Watch Party o 4K sin tener el plan ya ve el aviso de mejora; es tu momento de mayor intención de compra.\n");
        if (m.cPro > 0) b.append("• Upsell Pro → Plus: si el 20% de tus ").append(m.cPro).append(" clientes Pro sube, ganas +").append(soles(Math.max(1, Math.round(m.cPro * 0.2)) * (P_PLUS - P_PRO))).append("/mes.\n");
        if (m.cPer > 0) b.append("• Upsell Personal → Plus: si el 20% de tus ").append(m.cPer).append(" clientes Personal sube, ganas +").append(soles(Math.max(1, Math.round(m.cPer * 0.2)) * (P_PLUS - P_PERSONAL))).append("/mes.\n");
        if (m.vip == 0) b.append("• Sin clientes aún: lanza «primer mes a mitad de precio» en Pro y muéstrale el Plus 4K como siguiente paso.\n");
        b.append("• Haz de Plus 4K el plan «familiar»: 4 pantallas + Control Remoto + 4K; destácalo en la pantalla de planes.\n");
        b.append("• Usa el botón «🎨 Crear Afiche» para promocionar estrenos VIP en redes con QR directo a la película.\n");
        b.append("• Aprovecha el Watch Party: cada invitación a un amigo es publicidad gratuita; ofrece un mes con descuento por cada amigo que se suscriba.\n");
    }

    // ---------- Utilidades ----------
    private String norm(String s) {
        if (s == null) return "";
        return Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).trim();
    }

    private boolean tiene(String q, String... claves) {
        for (String k : claves) if (q.contains(k)) return true;
        return false;
    }

    private int cnt(Map<String, Integer> mp, String genero) {
        if (mp == null || genero == null) return 0;
        String g = norm(genero);
        int t = 0;
        for (Map.Entry<String, Integer> e : mp.entrySet()) if (norm(e.getKey()).equals(g)) t += e.getValue() == null ? 0 : e.getValue();
        return t;
    }

    private Map.Entry<String, Integer> maxEntrada(Map<String, Integer> mp) {
        Map.Entry<String, Integer> best = null;
        for (Map.Entry<String, Integer> e : mp.entrySet())
            if (!norm(e.getKey()).equals("otro") && (best == null || e.getValue() > best.getValue())) best = e;
        return best;
    }

    // Primer número de la pregunta que sea >= minimo (evita confundir "4K" con una cantidad)
    private Double numero(String q, double minimo) {
        Matcher nm = NUM_RE.matcher(q.replace("4k", " "));
        while (nm.find()) {
            try {
                double v = Double.parseDouble(nm.group(1).replace(',', '.'));
                if (v >= minimo) return v;
            } catch (NumberFormatException ignored) { }
        }
        return null;
    }

    private String soles(double v) {
        return String.format(Locale.US, "S/ %,.2f", v);
    }

    private String pct(double v) {
        return String.format(Locale.US, "%.1f%%", v);
    }

    // ---------- Acceso a datos: Supabase (con respaldo si falla) ----------

    private JsonNode leer(String ruta) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(supabaseUrl + "/rest/v1/" + ruta))
                .header("apikey", supabaseKey)
                .timeout(Duration.ofSeconds(6))
                .GET().build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) {
            String c = res.body() == null ? "" : res.body();
            if (c.length() > 300) c = c.substring(0, 300);
            throw new IllegalStateException("Supabase respondió HTTP " + res.statusCode() + ": " + c);
        }
        return mapper.readTree(res.body());
    }

    private Pelicula mapear(JsonNode n) {
        Pelicula p = new Pelicula(
                n.path("id").asInt(),
                n.path("titulo").asText(""),
                n.path("genero").asText(""),
                n.path("calificacion").asDouble(0),
                n.path("youtube_id").asText(""),
                n.path("portada_url").asText(""),
                n.path("es_vip").asBoolean(false));
        p.anio = n.path("anio").asInt(0);
        p.pais = n.path("pais").asText("");
        p.director = n.path("director").asText("");
        p.sinopsis = n.path("sinopsis").asText("");
        p.estreno = n.path("fecha_estreno").asText("");
        return p;
    }

    private Map<Integer, Pelicula> cargarCatalogo() {
        Map<Integer, Pelicula> catalogo = new LinkedHashMap<>();
        Map<Integer, List<Integer>> enlaces = new HashMap<>();
        try {
            for (JsonNode n : leer("peliculas?select=*&order=id")) {
                Pelicula p = mapear(n);
                catalogo.put(p.id, p);
                List<Integer> ids = new ArrayList<>();
                for (JsonNode r : n.path("relacionadas")) ids.add(r.asInt());
                enlaces.put(p.id, ids);
            }
            if (catalogo.isEmpty()) throw new IllegalStateException("La tabla peliculas está vacía (o sin permiso SELECT para anon)");
        } catch (Exception e) {
            ultimoOrigen = "respaldo";
            ultimoError = String.valueOf(e.getMessage());
            System.err.println("[StreamFlix] Usando catálogo de respaldo: " + ultimoError);
            return catalogoRespaldo();
        }
        for (Map.Entry<Integer, List<Integer>> en : enlaces.entrySet()) {
            Pelicula p = catalogo.get(en.getKey());
            for (int idRel : en.getValue()) {
                Pelicula rel = catalogo.get(idRel);
                if (rel != null) p.relacionadas.add(rel);
            }
        }
        ultimoOrigen = "supabase";
        ultimoError = "";
        return catalogo;
    }

    private static Pelicula mk(int id, String t, String g, double c, String yt, boolean vip, int anio, String pais, String dir, String sin) {
        Pelicula p = new Pelicula(id, t, g, c, yt, "https://img.youtube.com/vi/" + yt + "/hqdefault.jpg", vip);
        p.anio = anio; p.pais = pais; p.director = dir; p.sinopsis = sin;
        return p;
    }

    private Map<Integer, Pelicula> catalogoRespaldo() {
        Pelicula p1 = mk(1, "Spring", "Fantasía", 8.3, "WhWc3b3KhnY", false, 2019, "Países Bajos - Blender Studio", "Andy Goralczyk",
                "Una joven pastora y su perro enfrentan a los espíritus del bosque para que llegue la primavera.");
        Pelicula p2 = mk(2, "Sintel", "Aventura", 8.7, "eRsGyueVLvQ", true, 2010, "Países Bajos - Blender Foundation", "Colin Levy",
                "Una joven guerrera emprende un viaje para encontrar a su dragón bebé.");
        Pelicula p3 = mk(3, "Tears of Steel", "Ciencia Ficción", 8.4, "R6MlUcmOul8", true, 2012, "Países Bajos - Blender Institute", "Ian Hubert",
                "Un grupo de guerreros y científicos intenta salvar el mundo de unos robots gigantes.");
        Pelicula p4 = mk(4, "Cosmos Laundromat", "Ciencia Ficción", 8.1, "Y-rmzh0PI3c", false, 2015, "Países Bajos - Blender Institute", "Mathieu Auvray",
                "Una oveja desanimada conoce a un extraño vendedor que le ofrece nuevas vidas.");
        Pelicula p5 = mk(5, "Charge", "Acción", 8.6, "UXqq0ZvbOnk", true, 2022, "Países Bajos - Blender Studio", "Hjalti Hjalmarsson",
                "Un cortometraje de acción lleno de intensidad y ritmo.");
        Pelicula p6 = mk(6, "Wing It!", "Comedia", 8.2, "u9lj-c29dxI", false, 2023, "Países Bajos - Blender Studio", "Rik Schutte",
                "Una comedia animada llena de humor y situaciones inesperadas.");
        p1.relacionadas.addAll(List.of(p2, p4));
        p2.relacionadas.add(p3);
        p4.relacionadas.add(p5);
        p5.relacionadas.add(p6);

        Map<Integer, Pelicula> catalogo = new LinkedHashMap<>();
        for (Pelicula p : List.of(p1, p2, p3, p4, p5, p6)) catalogo.put(p.id, p);
        return catalogo;
    }

    private List<Pelicula> estrenosRespaldo() {
        Pelicula a = mk(1, "Charge — Estreno Exclusivo VIP", "Acción", 8.6, "UXqq0ZvbOnk", true, 2026, "Países Bajos - Blender Studio", "Hjalti Hjalmarsson",
                "Llega a StreamFlix el cortometraje de acción más intenso del año.");
        a.estreno = "2026-12-20";
        Pelicula b = mk(2, "Wing It! — Estreno Familiar", "Comedia", 8.2, "u9lj-c29dxI", false, 2026, "Países Bajos - Blender Studio", "Rik Schutte",
                "Una comedia para toda la familia que llega muy pronto.");
        b.estreno = "2027-01-10";
        Pelicula c = mk(3, "Cosmos Laundromat — Edición Especial", "Ciencia Ficción", 8.1, "Y-rmzh0PI3c", false, 2026, "Países Bajos - Blender Institute", "Mathieu Auvray",
                "Una edición especial de este viaje surrealista por el cosmos.");
        c.estreno = "2027-01-25";
        return new ArrayList<>(List.of(a, b, c));
    }
}
