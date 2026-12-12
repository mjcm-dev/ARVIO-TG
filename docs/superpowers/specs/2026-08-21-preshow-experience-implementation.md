# ESPECIFICACIÓN DE IMPLEMENTACIÓN — ARVIO PreShow Experience + Infraestructura de Fork

> **Documento autocontenido.** Un agente nuevo debe poder ejecutarlo sin re-analizar el repositorio.
> Referencias de línea basadas en commit `daa32557` (pueden derivar ±unas líneas; los símbolos indicados son estables).
> Fecha: 2026-08-21. Estado: aprobado por el propietario del proyecto.

## 0. Estado de ejecución (2026-08-21)

| Fase | Contenido | Estado |
|---|---|---|
| F0 | Infraestructura fork (CI releases, guardas, versionado, config Netlify) | ✅ Completa — compilación verificada. Pendiente MANUAL del propietario: renombrar/crear fork `mjcm-dev/ARVIO-TG` en GitHub, secrets de firma, `git push -u origin main` |
| F1 | Capa de datos (modelos, feedback+sync, config remota, recommender, ajustes cloud) | ✅ Completa — compila + tests verdes (`PreshowLogicTest`) |
| F2 | Motor del player (`player/preshow/PreshowController.kt`, integración `PlayerViewModel.loadMedia` + gates, MediaSource YouTube/MP4/HLS en PlayerScreen, auto-avance ENDED/error, telemetría dispose) | ✅ Completa |
| F3 | UI (overlay chip + Skip/Skip All en `PreshowOverlay.kt`, strings es/en, ajustes móvil + TV seccionada + TV legacy, SettingsViewModel) | ✅ Completa |
| F4 | Verificación final (compilación variantes + tests + smoke manual) | ⏳ Compilación playDebug + tests OK; falta smoke en dispositivo |

**Modificación aprobada**: la intro va DESPUÉS de los trailers; sin intros en el JSON la cola es solo trailers (y si no hay trailers, no hay PreShow). Implementado así.

**Archivos clave creados/modificados en F2/F3**:
- Nuevo: `app/src/main/kotlin/com/arflix/tv/player/preshow/PreshowController.kt` (tryBuild/advance/skipRemaining, cooldown 12 h, timeouts)
- Nuevo: `app/src/main/kotlin/com/arflix/tv/ui/screens/player/PreshowOverlay.kt`
- `PlayerViewModel.kt`: campos UiState `preshowActive/preshowItem/preshowIndex/preshowCount/preshowSkipRevealed`; integración en el bloque provided-stream de `loadMedia`; `onPreshowItemFinished/skipCurrentPreshow/skipAllPreshow/onPreshowSessionEnded/startPreshowItem/finishPreshow`; gate al inicio de `saveProgress`
- `PlayerScreen.kt`: factory `preshowMediaSourceFactory` (YoutubeChunkedDataSourceFactory); rama PreShow en el LaunchedEffect de reproducción (sin puerta de subtítulos); auto-avance en poll loop; rama PreShow en DisposableEffect; overlay cableado con `preshowSkipFocusRequester`
- `CloudSyncRepository.kt`: `readPreshowSettings()/writePreshowSettings()`
- Ajustes: `SettingsViewModel` (`setPreshowEnabled/setPreshowIntroEnabled/cyclePreshowTrailerCount`), `SettingsScreen` (móvil ~L4576, TV seccionada filas 42/43/44, TV legacy `GeneralSettings`)


## 1. Objetivo

En ARVIO (app Android Kotlin/Compose/Media3, paquete raíz `app/src/main/kotlin/com/arflix/tv/`), implementar:

1. **Fork propio con CI de releases** (el propietario desarrolla sobre su copia; la app instalada se auto-actualiza desde SU fork).
2. **PreShow Experience**: al reproducir una **película** (nunca series/IPTV/casting), insertar antes del contenido una cola con este orden exacto:
   - **(a)** 2 trailers recomendados según la película a ver.
   - **(b)** 1 intro de cine estilo 80s-90s (tipo "preparados para ver la película", era Movierecord) — SOLO si hay intros configuradas en el JSON remoto; si no hay, la cola termina tras los trailers.
   - Cada elemento es saltable individualmente + botón "Skip All".
   - Si la cola resultante queda vacía (sin trailers ni intros), el PreShow se omite y va directo a la película.
   - El sistema aprende (visto/saltado) para variar recomendaciones futuras.

## 2. Decisiones cerradas (NO re-decidir)

| # | Aspecto | Decisión |
|---|---|---|
| D1 | Activación | Solo película **no vista**, iniciada desde 0 (`startPositionMs < 30_000`). Nunca en resume, series, IPTV/live, casting |
| D2 | UX salto | Botón individual ("Skip Intro"/"Skip Trailer", aparece a los ~5 s) + botón "Skip All" |
| D3 | Aprendizaje | DataStore local por perfil + sync cloud vía `account_sync_items` scope `"preshow"` (**sin migración SQL**) |
| D4 | Recomendación | TMDB `recommendations ∪ similar` de la película + scoring propio |
| D5 | Config remota | JSON estático en Netlify: `netlify-arvio-tv-site/config/preshow.json` servido en `https://arvio.tv/config/preshow.json`; fallback automático a `raw.githubusercontent.com/<owner>/<repo>/main/netlify-arvio-tv-site/config/preshow.json`; último recurso: defaults compilados |
| D6 | Vídeos intros | Internet Archive, URLs directas `https://archive.org/download/<item>/<file>.mp4` (OkHttp sigue redirects; soporta Range) |
| D7 | Kill-switch | Efectivo = `remoto.enabled AND usuario.preshow_enabled`. Sin red nunca rompe nada |

## 3. Mapa del código existente (contexto para el ejecutor)

**Arquitectura**: single-Activity Compose, Hilt, Retrofit, **DataStore Preferences (NO hay Room)**, Gson, sync cloud Supabase/Netlify. Variantes: `play`/`sideload` × `debug`/`staging`/`release`.

### Reproductor (`ui/screens/player/`)

| Símbolo | Ubicación | Hecho clave |
|---|---|---|
| `PlayerScreen(...)` | PlayerScreen.kt:242 | Params: mediaType, mediaId, season/episode, imdbId, streamUrl, startPositionMs, isLiveStream, onBack, onPlayNext |
| ExoPlayer build | PlayerScreen.kt:996–1416 | Único listener grande con failover L1108–1317 |
| **Trigger de reproducción** | PlayerScreen.kt:1670–1868 | `LaunchedEffect(uiState.selectedStreamUrl, uiState.streamSelectionNonce)` → construye UN `MediaItem`/`MediaSource` (HLS L1807/DASH/progresivo) → `setMediaSource` + `prepare()` |
| Poll loop | PlayerScreen.kt:2185–2484 | `onPlaybackPosition()`, `saveProgress()` periódico L2431, gate "Up Next" en STATE_ENDED L2456–2477 |
| `tryAdvanceToNextStream` | PlayerScreen.kt:756–819 | Patrón de auto-avance en error (reutilizable para saltar item fallido) |
| `SkipIntroButton` | SkipIntroButton.kt:51–148 | Overlay BottomEnd zIndex(5f), auto-hide 15 s, roba foco D-pad; cableado en PlayerScreen.kt:3272–3291 con `skipIntroFocusRequester` L404 |
| `PlayerViewModel.loadMedia(...)` | PlayerViewModel.kt:468 | **Punto de enganche del PreShow**. Resetea estado por vídeo L528–557 |
| Skip-intervalos | PlayerViewModel.kt:1297–1346, SkipIntroRepository.kt | `fetchSkipIntervals` (solo TV), `activeSkipInterval`, `dismissSkipInterval` |
| Tracking a suprimir en PreShow | PlayerViewModel.kt:3949/4051/4235 | `saveProgress` (watch history + Trakt scrobble + marcar vista) |

### Datos

| Símbolo | Ubicación | Patrón a copiar |
|---|---|---|
| `TmdbApi` | data/api/TmdbApi.kt | `getRecommendations` L109, `getSimilar` L101, `getVideos` L124 (`TmdbVideo{key,site,type,official}`) |
| `MediaRepository.getTrailerKey(type, mediaId)` | MediaRepository.kt:3192–3214 | Devuelve mejor YouTube key con fallback de idioma — **usar tal cual** |
| `InAppYouTubeExtractor.extractPlaybackSource(url)` | data/api/YouTubeExtractor.kt:166 | → `TrailerPlaybackSource(videoUrl, audioUrl?)`: prioriza **manifest HLS**, luego progresivo, luego adaptativo; caché 5 min; `evictCache(key)` |
| `YoutubeChunkedDataSourceFactory` | data/api/YoutubeChunkedDataSourceFactory.kt | Anti-throttling googlevideo |
| Mezcla A/V YouTube | ui/components/TrailerPlayer.kt:116–127 | `MergingMediaSource(v, a)` con `DefaultMediaSourceFactory(YoutubeChunkedDataSourceFactory())` — **copiar este patrón** |
| DataStores | util/DataStores.kt:8–12 | `context.settingsDataStore`, `traktDataStore`, … |
| Claves por perfil | data/repository/ProfileManager.kt:106–146 | `profileBooleanKey("preshow_enabled")` etc. |
| Lista JSON en DataStore | WatchlistRepository.kt:34–42, 485–518 | Gson `TypeToken` + `invalidationBus.markDirty(scope)` — **patrón para PreshowFeedbackStore** |
| Scopes sync | CloudSyncInvalidationBus.kt:10–20 | Enum `CloudSyncScope`; añadir `PRESHOW` |
| Push/pull genérico delta | AuthRepository.kt:1793/1809/1829 | `pushAccountSyncItems` / `pullAccountSyncDelta` / `pullAccountSyncItems` — **ya existen, reutilizar con scope="preshow"** |
| Settings snapshot | CloudSyncRepository.kt:266–299 (data class), 603 (lectura), 1310 (escritura) | `CloudProfileSettings` — añadir campos preshow |
| Settings UI | SettingsScreen.kt TV ~L959/L5959, móvil ~L4526–4553; SettingsViewModel.kt:302/1352 | Patrón `setTrailerAutoPlay` |
| Entrada Play película | DetailsScreen.kt:451–487 + autoplay effect L351–402 → `onNavigateToPlayer` | Ruta Player en AppNavigation.kt:84–119/488–604 |
| DI | di/AppModule.kt | `@Provides` estándar; repos con `@Inject constructor` + `@Singleton` |
| Versión/updater | app/build.gradle.kts:37–40; updater/AppUpdateRepository.kt:58 | `versionCode 310`/`"1.9.995"`; updater lee `api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest` |
| Site Netlify | netlify-arvio-tv-site/ (+netlify.toml `publish="."`) | Añadir `config/preshow.json` + headers |
| Workflows existentes | .github/workflows/: actionlint, build-check, deploy-web, ios-* | **No hay workflow de release Android** — crear uno |

## 4. FASE 0 — Infraestructura de fork

> Objetivo: el propietario desarrolla en su fork y sus APKs se auto-actualizan desde él.

1. **Fork + remotos** (manual/guía): fork `github.com/<user>/ARVIO`; local: `git remote rename origin upstream` && `git remote add origin git@github.com:<user>/ARVIO.git` && `git push -u origin main`.
2. **Updater → fork**: en `app/build.gradle.kts:39-40`, `GITHUB_OWNER="<user>"`, `GITHUB_REPO="ARVIO-TG"`.
3. **Versionado anti-colisión**: regla `versionCode = versionCodeUpstream + 1000` (primera release fork: `1310`), `versionName = "<upstream>-fork.<n>"` (ej. `"1.9.995-fork.1"`). Documentarlo en RELEASE_NOTES.
4. **Workflow de release** `.github/workflows/release-android.yml` (NUEVO):
   - Trigger: `push: tags: ['v*']` + `workflow_dispatch`.
   - Steps: checkout → JDK 17 → decodificar keystore desde secrets (`KEYSTORE_BASE64` → archivo + `keystore.properties`) → `./gradlew :app:assembleSideloadRelease` → `softprops/action-gh-release` adjuntando APK de `app/build/outputs/apk/sideload/release/`.
   - Secrets requeridos en el fork: `KEYSTORE_BASE64`, `KEYSTORE_PROPERTIES` (o las 4 claves sueltas según `keystore.properties.template`).
5. **Guardas CI heredado**: en `deploy-web.yml` y workflows con secretos inexistentes, añadir condición `if: github.repository == 'ProdigyV21/ARVIO'` (en el fork quedan skipeados, no en rojo).
6. **Config remota accesible**: crear `netlify-arvio-tv-site/config/preshow.json` (schema §5.1) + headers en su `netlify.toml` (`for="/config/*"` → `Cache-Control: public, max-age=300`). El propietario podrá vincular esa carpeta a su propia cuenta Netlify gratis; mientras tanto el fallback raw.githubusercontent (D5) funciona sin configurar nada.

**Aceptación F0**: push de tag genera Release con APK sideload firmado; instalar versión fork sobre una original pide actualización solo si owner/repo apuntan al fork.

## 5. FASE 1 — Capa de datos PreShow (todo ficheros nuevos + tests)

### 5.1 Modelos — `domain/model/PreshowModels.kt`

```kotlin
enum class PreshowItemKind { INTRO, TRAILER }
data class PreshowItem(kind, title, tmdbId: Int?, youtubeKey: String?,
                       videoUrl: String?, audioUrl: String?, genreIds: List<Int>, durationHintMs: Long?)
data class PreshowQueue(items: List<PreshowItem>, movieTmdbId: Int, builtAtMs: Long)
data class PreshowRemoteConfig(version: Int, enabled: Boolean, defaultTrailerCount: Int, intros: List<PreshowIntroDef>)
data class PreshowIntroDef(id, title, url, weight: Double = 1.0)
```

### 5.2 `data/repository/PreshowConfigRepository.kt` (@Singleton)

- `suspend fun getConfig(forceRefresh: Boolean = false): PreshowRemoteConfig`
- Cadena: DataStore last-known-good (TTL 24 h) → GET `Constants.PRESHOW_CONFIG_URL` (nueva constante en `util/Constants.kt`, valor `https://arvio.tv/config/preshow.json`) → fallback raw.githubusercontent del fork → defaults compilados (`enabled=true, count=2, intros=[]`).
- `fun pickIntro(config): PreshowIntroDef?` — weighted random + no repetir la última intro usada si hay ≥2 (leer `introStats` de FeedbackStore).
- Parseo Gson tolerante (campos ausentes → defaults).

### 5.3 `data/repository/PreshowFeedbackStore.kt` (@Singleton)

Clave DataStore por perfil: `preshow_state_v1` (patrón WatchlistRepository: objeto JSON único vía Gson).

```kotlin
data class PreshowState(
  trailerFeedback: Map<String, PreshowTrailerFeedback>,   // key = tmdbId.toString()
  genreStats: Map<String, PreshowGenreStat>,              // key = genreId
  introStats: Map<String, PreshowIntroStat>,
  moviePreshowHistory: Map<String, Long>,                 // tmdbId -> última vez que se mostró preshow (cooldown 12 h)
  lastSavedAt: Long
)
// PreshowTrailerFeedback(tmdbId, title, genreIds, timesShown, timesWatched, timesSkipped, lastShownAtMs, sumWatchFraction)
```

API: `getState()`, `recordTrailerResult(item, outcome: WATCHED|SKIPPED|PARTIAL, watchFraction)`, `recordIntroShown(id)`, `recordMoviePreshow(tmdbId)`, todo con `edit{}` atómico + `invalidationBus.markDirty(CloudSyncScope.PRESHOW, profileId)`.

### 5.4 `data/repository/PreshowRecommender.kt` (@Singleton)

`suspend fun recommend(movieTmdbId, movieGenreIds, count): List<PreshowItem>`

1. Candidatos: `tmdbApi.getRecommendations("movie", id)` ∪ `getSimilar("movie", id)`, dedupe por id, filtrar `MediaType.MOVIE`, excluir la propia película y películas ya vistas (consulta a `WatchHistoryRepository`/watched).
2. Trailer keys en paralelo (semáforo 4) con `mediaRepository.getTrailerKey`; descartar sin key. Caché en memoria (LRU 200, TTL 30 días) opcional.
3. **Score**: `score = 0.4·normPopularity + 0.4·genreAffinity + 0.2·novelty − penalties`
   - `genreAffinity = (watched_g + 1) / (shown_g + 2)` por género del candidato, promediado (Laplace).
   - `novelty = 1` si nunca mostrado; `0.25` si mostrado <14 días; `0.6` si >14 días.
   - Cold start (sin feedback): orden por popularity.
4. **Diversidad**: entre los elegidos, si comparten género primario y hay alternativa con otro género, sustituir.
5. Resolver cada elegido con `InAppYouTubeExtractor` (HLS→videoUrl; adaptativo→videoUrl+audioUrl).

### 5.5 Settings + sync

- Claves perfil: `preshow_enabled`(default true), `preshow_intro_enabled`(true), `preshow_trailer_count`(null → usa remoteConfig).
- `CloudProfileSettings` (CloudSyncRepository.kt:266): añadir 3 campos + lectura L603 + escritura L1310.
- Sync aprendizaje: en `AuthRepository` ya existen `pushAccountSyncItems`/`pullAccountSyncItems` → usar scope `"preshow"`, `entity_key="state_v1"`, payload = JSON de `PreshowState`. Merge simple last-writer-wins por `lastSavedAt`.

### 5.6 Tests unitarios (`app/src/test/…` o `src/testPlay/…` siguiendo existentes)

Scoring/novelty/diversidad (con TmdbApi fake), parseo config tolerante, serialización round-trip de `PreshowState`, weighted-random con seed fijo.

**Aceptación F1**: `./gradlew :app:testPlayDebugUnitTest` verde; `./gradlew :app:compilePlayDebugKotlin` compila.

## 6. FASE 2 — Integración en reproducción

### 6.1 `player/preshow/PreshowController.kt` (@Inject en PlayerViewModel)

Estado: `queue`, `index`, `phase(IDLE/BUILDING/PLAYING/DONE)`. API:

- `suspend fun tryBuild(mediaType, movieTmdbId, startPositionMs, isWatched): PreshowQueue?` — aplica TODAS las condiciones D1 + kill-switch D7 + cooldown 12 h de `moviePreshowHistory`; timeout global 4 s (devuelve lo que tenga). **Orden de la cola: trailers primero, intro al final** (si hay intros configuradas); si la cola queda vacía → null → sin preshow.
- `fun currentItem(): PreshowItem?`
- `fun advance(reason, watchFraction)` → graba feedback y devuelve siguiente item o `null` (= arrancar película).
- `fun skipAll()` → graba todos los restantes como SKIPPED y devuelve null.

### 6.2 Cambios en `PlayerViewModel.loadMedia()` (PlayerViewModel.kt:468)

Tras resolver el stream de la película: si `controller.tryBuild(...) != null` → `_uiState.preshowActive=true`, `selectedStreamUrl` = fuente del primer item (siempre un trailer: ya resuelto por recommender; la intro, si existe, va al final de la cola con su videoUrl directo) + `streamSelectionNonce++`. La película queda como `pendingPostPreshowStream`. Al agotarse la cola: restaurar flujo normal (mismo camino que hoy). `loadMedia` continúa intacto para subtítulos/skip-intervals SOLO de la película.

### 6.3 Gates durante `preshowActive`

Condicionar: `saveProgress` (L3949/4051/4235), scrobble Trakt, `hasMarkedWatched`, Discord RPC, `fetchSkipIntervals` (L775–787/910–914), escrituras watch-history. El poll loop de posición SÍ corre (para detectar STATE_ENDED y fracción vista).

### 6.4 Cambios en `PlayerScreen.kt`

- Selección de MediaSource (L1807–1823): rama nueva — si item preshow con `audioUrl != null` → `MergingMediaSource` con factory chunked (patrón TrailerPlayer.kt:119–122); si `videoUrl` es manifest HLS (.m3u8) → ruta HLS existente; intro MP4 Archive → ruta progresiva existente (OkHttp sigue redirects).
- Error en item preshow → `controller.advance(ERROR)` y preparar siguiente (patrón `tryAdvanceToNextStream` L756, pero sin selector de fuentes).
- STATE_ENDED con `preshowActive` → `advance(ENDED)` en vez del gate Up Next (L2456).
- Botón Back durante preshow → comportamiento normal (salir) + `advance(PARTIAL, fraction)` previo.

**Aceptación F2**: compilación + prueba manual en emulador TV: película desde Details → intro → trailer → película con subtítulos/progreso normales; series e IPTV 100 % intactas; modo avión → película directa.

## 7. FASE 3 — UX y ajustes

1. `ui/components/PreshowSkipControls.kt` (nuevo, clona patrón SkipIntroButton): botón principal "Skip Intro/Skip Trailer" visible tras 5 s de reproducción del item + botón secundario "Skip All"; foco D-pad (FocusRequester, roba foco cuando controles ocultos), zIndex(5f), BottomEnd. Cablear en PlayerScreen junto a L3272.
2. Chip inferior: "A continuación: {título}" al inicio de cada item; "Tu película empieza a continuación" en el último.
3. Settings UI: sección reproducción TV (~L5959) y móvil (~L4526): toggle PreShow, toggle Intro, contador trailers (Off/1/2/3). Strings en `values` (en) y `values-es`; resto de idiomas caen al default.
4. Sync cloud activo (marcas dirty ya emitidas en F1).

**Aceptación F3**: recorrido completo de ajustes en TV + móvil/tablet; desactivar PreShow surte efecto inmediato; dos dispositivos con misma cuenta comparten feedback (verificar payload en `account_sync_items` scope `preshow`).

## 8. FASE 4 — Pulido y QA

- Analítica opcional: eventos `preshow_shown`/`preshow_skipped` vía edge function `app-usage-event` (patrón existente).
- Matriz QA: resume>30 s, película ya vista, reintento tras fallo de stream (no debe repetir preshow — cooldown sesión), casting, IPTV, series, perfiles múltiples, kill-switch remoto `enabled:false`, Archive caído, extractor YouTube devolviendo null, 0 intros en config.
- Tag git por fase (`preshow-f1`…) para rollback trivial; release solo al final.

## 9. Riesgos → mitigaciones

| Riesgo | Mitigación |
|---|---|
| Archive lento/caído | Timeout 4 s cola → película directa; Range/redirects OK en OkHttp |
| Extractor YouTube 403 | Prioridad HLS; `evictCache`; auto-avance; nunca bloquea la película |
| Conflictos futuros con upstream | Lógica 100 % en ficheros nuevos; diffs en PlayerScreen/VM quirúrgicos; rebases frecuentes |
| Feature molesta | Kill-switch triple (remoto/local/cooldown) |

## 10. Comandos de verificación globales

```bash
./gradlew :app:compilePlayDebugKotlin
./gradlew :app:testPlayDebugUnitTest
./gradlew :app:assembleSideloadDebug && ./gradlew :app:installSideloadDebug
```
