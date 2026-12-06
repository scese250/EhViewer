package com.hippo.ehviewer.translator.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DragIndicator
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hippo.ehviewer.translator.OcrManager
import com.hippo.ehviewer.translator.PageLayoutDebugSnapshot
import com.hippo.ehviewer.translator.PageTranslation
import com.hippo.ehviewer.translator.PageTranslator
import com.hippo.ehviewer.translator.RetranslateProgress
import com.hippo.ehviewer.translator.TranslationCache
import com.hippo.ehviewer.translator.TranslationStatus
import com.hippo.ehviewer.translator.TranslatorSettings
import com.hippo.ehviewer.util.addTextToClipboard
import java.util.Locale
import kotlinx.coroutines.launch

private const val SECTION_LANGUAGES = "languages"
private const val SECTION_AI = "ai"
private const val SECTION_OCR = "ocr"
private const val SECTION_STYLE = "style"
private const val SECTION_FIT = "fit"
private const val SECTION_PRELOAD = "preload"
private const val SECTION_CACHE = "cache"
private const val SECTION_DEBUG = "debug"

/**
 * Compact translator dialog: the log and the two translate actions are always
 * on screen; everything else lives in one category that opens at a time, so
 * the sheet does not become a wall of sliders.
 */
@Composable
fun TranslatorSettingsDialog(
    settings: TranslatorSettings,
    maxBatchSize: Int,
    status: TranslationStatus,
    translation: PageTranslation?,
    layoutDebug: PageLayoutDebugSnapshot? = null,
    retranslateProgress: RetranslateProgress?,
    onTranslateCurrent: () -> Unit,
    onRetranslateNext: (Int) -> Unit,
    onCancel: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val batchLimit = maxBatchSize.coerceAtLeast(1)
    val retranslateCount = minOf(settings.batchSize, batchLimit).coerceAtLeast(1)
    val redoProgress = retranslateProgress
    LaunchedEffect(batchLimit) {
        if (settings.batchSize > batchLimit) settings.batchSize = batchLimit
    }
    var isTestingKey by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var isTestSuccess by remember { mutableStateOf(false) }
    var isTestingOthersKey by remember { mutableStateOf(false) }
    var othersTestResult by remember { mutableStateOf<String?>(null) }
    var isOthersTestSuccess by remember { mutableStateOf(false) }
    var selectedAiTab by remember { mutableIntStateOf(0) }
    var openSection by remember { mutableStateOf<String?>(null) }
    var cacheStamp by remember { mutableIntStateOf(0) }
    var confirmClearCache by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val keys = settings.getGeminiApiKeys()
    val context = LocalContext.current
    var isDownloadingModel by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableIntStateOf(0) }
    var downloadError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(openSection) {
        if (openSection == SECTION_OCR) {
            val available = OcrManager.checkModuleAvailability(context)
            if (settings.ocrModelDownloaded != available) {
                settings.ocrModelDownloaded = available
                if (!available) {
                    settings.ocrFallbackEnabled = false
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Translation settings",
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                // Log de la traducción de esta página.
                TranslationStatusCard(status = status, translation = translation, settings = settings)

                Spacer(modifier = Modifier.height(8.dp))

                // Both buttons hug their label: the old fixed halves left a
                // blank gap after "Translate". When they do not fit side by
                // side, the second one moves to the next line.
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onTranslateCurrent,
                        enabled = !status.isBusy,
                    ) {
                        if (status.isBusy) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            Text(
                                text = when (status) {
                                    is TranslationStatus.Failed -> "Retry"
                                    TranslationStatus.Done -> "Translate again"
                                    else -> "Translate page"
                                },
                                maxLines = 1,
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = { onRetranslateNext(retranslateCount) },
                        enabled = !status.isBusy && redoProgress == null,
                    ) {
                        if (redoProgress != null) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Translating ${redoProgress.done + 1} of ${redoProgress.total}…",
                                fontSize = 11.sp,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                            )
                        } else {
                            Text(
                                text = "Redo translation next $retranslateCount ${pageWord(retranslateCount)}",
                                fontSize = 11.sp,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Pausa de la traducción automática: vive fuera de las
                // categorías porque se usa a mitad de lectura.
                SettingSwitch(
                    title = if (settings.autoTranslate) "Translation: on" else "Translation: paused",
                    subtitle = if (settings.autoTranslate) {
                        "Translates the current page and the next ones while you read. Tap to pause."
                    } else {
                        "Nothing is translated on its own; use \"Translate page\" when you want it. Tap to resume."
                    },
                    checked = settings.autoTranslate,
                    onCheckedChange = { settings.autoTranslate = it },
                )

                Spacer(modifier = Modifier.height(12.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(12.dp))

                val secondarySummary = TranslatorSettings.parseSecondaryLanguages(settings.secondarySourceLangs)
                    .filterNot { it.equals(settings.sourceLang.trim(), ignoreCase = true) }
                    .takeIf { it.isNotEmpty() }
                    ?.joinToString(", ")
                    ?.let { " (+ $it)" }
                    .orEmpty()
                Text(
                    text = "${settings.sourceLang}$secondarySummary → ${settings.targetLang}",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                // The model is the only engine now, so an empty key list is the
                // one thing that stops the page from being translated.
                val othersKeys = settings.getOthersAiApiKeys()
                if (keys.isEmpty() && othersKeys.isEmpty()) {
                    TextButton(onClick = { openSection = SECTION_AI }) {
                        Text(
                            text = "No API key yet, add one in AI",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Categorías: solo una abierta a la vez.
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    CategoryChip("Languages", openSection == SECTION_LANGUAGES) {
                        openSection = nextSection(openSection, SECTION_LANGUAGES)
                    }
                    CategoryChip("IA", openSection == SECTION_AI) {
                        openSection = nextSection(openSection, SECTION_AI)
                    }
                    CategoryChip("OCR", openSection == SECTION_OCR) {
                        openSection = nextSection(openSection, SECTION_OCR)
                    }
                    CategoryChip("Style", openSection == SECTION_STYLE) {
                        openSection = nextSection(openSection, SECTION_STYLE)
                    }
                    CategoryChip("Fit", openSection == SECTION_FIT) {
                        openSection = nextSection(openSection, SECTION_FIT)
                    }
                    CategoryChip("Batch", openSection == SECTION_PRELOAD) {
                        openSection = nextSection(openSection, SECTION_PRELOAD)
                    }
                    CategoryChip("Cache", openSection == SECTION_CACHE) {
                        openSection = nextSection(openSection, SECTION_CACHE)
                        confirmClearCache = false
                        // Re-read the size every time the group is opened.
                        cacheStamp++
                    }
                    CategoryChip("Debug", openSection == SECTION_DEBUG) {
                        openSection = nextSection(openSection, SECTION_DEBUG)
                    }
                }

                AnimatedVisibility(visible = openSection == SECTION_LANGUAGES) {
                    Column {
                        SectionTitle("Translation languages")

                        OutlinedTextField(
                            value = settings.sourceLang,
                            onValueChange = { settings.sourceLang = it },
                            label = { Text("Language input") },
                            placeholder = { Text("Japanese") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        OutlinedTextField(
                            value = settings.secondarySourceLangs,
                            onValueChange = { settings.secondarySourceLangs = it },
                            label = { Text("Secondary input languages") },
                            placeholder = { Text("English, Chinese (optional)") },
                            supportingText = {
                                Text("Comma-separated. Translated automatically without editing the prompt.")
                            },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        OutlinedTextField(
                            value = settings.targetLang,
                            onValueChange = { settings.targetLang = it },
                            label = { Text("Language output") },
                            placeholder = { Text("English") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )
                    }
                }

                AnimatedVisibility(visible = openSection == SECTION_AI) {
                    Column {
                        SettingSwitch(
                            title = "Coordinate ruler",
                            subtitle = "Draws a subtle 0-1000 coordinate ruler on the image sent to the AI to reduce box drift",
                            checked = settings.visionCoordinateRuler,
                            onCheckedChange = { settings.visionCoordinateRuler = it },
                        )

                        Spacer(modifier = Modifier.height(6.dp))

                        TabRow(
                            selectedTabIndex = selectedAiTab,
                            containerColor = Color.Transparent,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 8.dp)
                                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
                                .clip(RoundedCornerShape(8.dp)),
                            divider = {},
                        ) {
                            Tab(
                                selected = selectedAiTab == 0,
                                onClick = { selectedAiTab = 0 },
                                text = { Text("Gemini AI") },
                            )
                            Tab(
                                selected = selectedAiTab == 1,
                                onClick = { selectedAiTab = 1 },
                                text = { Text("Others AI") },
                            )
                        }

                        if (selectedAiTab == 0) {
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    if (settings.othersAiUseAsMain) {
                                        Card(
                                            colors = CardDefaults.cardColors(
                                                containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f),
                                            ),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(10.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.Info,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.error,
                                                    modifier = Modifier.size(20.dp),
                                                )
                                                Spacer(modifier = Modifier.width(8.dp))
                                                Text(
                                                    text = "Gemini is disabled",
                                                    fontWeight = FontWeight.Bold,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                                )
                                            }
                                        }

                                        Spacer(modifier = Modifier.height(8.dp))

                                        SettingSwitch(
                                            title = "Use as fallback",
                                            subtitle = "Used as fallback if Others AI rejects the image",
                                            checked = settings.geminiUseAsFallback,
                                            onCheckedChange = { settings.geminiUseAsFallback = it },
                                        )

                                        Spacer(modifier = Modifier.height(10.dp))
                                    }

                                    Text(
                                        text = "API keys:",
                                        fontWeight = FontWeight.SemiBold,
                                        style = MaterialTheme.typography.bodySmall,
                                    )

                                    Spacer(modifier = Modifier.height(6.dp))

                                    // One field per key. The settings keep them as a
                                    // single text, so every edit is written back.
                                    val apiKeys = remember {
                                        mutableStateListOf<String>().apply {
                                            addAll(settings.getGeminiApiKeys().ifEmpty { listOf("") })
                                        }
                                    }
                                    var revealedKey by remember { mutableStateOf(-1) }
                                    val publishKeys = {
                                        // A field left empty is never stored: only the
                                        // keys with text survive, so an accidental
                                        // "+" does not leave a blank entry behind.
                                        settings.geminiApiKeysRaw = apiKeys
                                            .map { it.trim() }
                                            .filter { it.isNotEmpty() }
                                            .joinToString("\n")
                                        testResult = null
                                    }

                                    apiKeys.forEachIndexed { index, key ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = "${index + 1}",
                                                modifier = Modifier.width(26.dp),
                                                textAlign = TextAlign.Center,
                                                fontWeight = FontWeight.SemiBold,
                                                style = MaterialTheme.typography.bodySmall,
                                            )
                                            OutlinedTextField(
                                                value = key,
                                                onValueChange = { value ->
                                                    val parts = value
                                                        .split('\n', '\r', ',', ';')
                                                        .map { it.trim() }
                                                        .filter { it.isNotEmpty() }
                                                    if (parts.size > 1) {
                                                        // Several keys pasted at once:
                                                        // each one gets its own field.
                                                        apiKeys[index] = parts.first()
                                                        apiKeys.addAll(index + 1, parts.drop(1))
                                                    } else {
                                                        apiKeys[index] = value.filterNot { it == '\n' || it == '\r' }
                                                    }
                                                    publishKeys()
                                                },
                                                modifier = Modifier.weight(1f),
                                                singleLine = true,
                                                placeholder = { Text("AIzaSy...") },
                                                visualTransformation = if (revealedKey == index) {
                                                    VisualTransformation.None
                                                } else {
                                                    PasswordVisualTransformation()
                                                },
                                                trailingIcon = {
                                                    IconButton(
                                                        onClick = {
                                                            revealedKey = if (revealedKey == index) -1 else index
                                                        },
                                                    ) {
                                                        Icon(
                                                            imageVector = if (revealedKey == index) {
                                                                Icons.Filled.VisibilityOff
                                                            } else {
                                                                Icons.Filled.Visibility
                                                            },
                                                            contentDescription = if (revealedKey == index) {
                                                                "Hide key"
                                                            } else {
                                                                "Show key"
                                                            },
                                                        )
                                                    }
                                                },
                                            )
                                            IconButton(
                                                onClick = {
                                                    if (apiKeys.size == 1) {
                                                        apiKeys[0] = ""
                                                    } else {
                                                        apiKeys.removeAt(index)
                                                    }
                                                    revealedKey = -1
                                                    publishKeys()
                                                },
                                            ) {
                                                Icon(
                                                    Icons.Filled.Close,
                                                    contentDescription = "Remove key ${index + 1}",
                                                )
                                            }
                                        }
                                    }

                                    // A single "+" under the last field: adding a key
                                    // always appends one at the end of the list.
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = 26.dp, end = 48.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        IconButton(
                                            onClick = {
                                                apiKeys.add("")
                                                revealedKey = -1
                                                publishKeys()
                                            },
                                        ) {
                                            Icon(Icons.Filled.Add, contentDescription = "Add another key")
                                        }
                                    }

                                    Text(
                                        text = "API keys work in parallel, so translation is faster.",
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )

                                    Spacer(modifier = Modifier.height(10.dp))

                                    Text(
                                        text = "Gemini model:",
                                        fontWeight = FontWeight.SemiBold,
                                        style = MaterialTheme.typography.bodySmall,
                                    )

                                    OutlinedTextField(
                                        value = settings.geminiModel,
                                        onValueChange = { settings.geminiModel = it.trim() },
                                        label = { Text("Model ID") },
                                        placeholder = { Text(TranslatorSettings.DEFAULT_GEMINI_MODEL) },
                                        modifier = Modifier.fillMaxWidth(),
                                        singleLine = true,
                                        trailingIcon = {
                                            IconButton(
                                                onClick = { settings.addGeminiModel(settings.geminiModel) },
                                                enabled = settings.geminiModel.isNotBlank(),
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.Add,
                                                    contentDescription = "Add to the quick selector",
                                                    modifier = Modifier.size(20.dp),
                                                )
                                            }
                                        },
                                    )

                                    Spacer(modifier = Modifier.height(6.dp))

                                    if (settings.geminiModels.isEmpty()) {
                                        Text(
                                            text = "Quick selector is empty: type a model ID and tap + to save it.",
                                            fontSize = 11.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    } else {
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(2.dp),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            settings.geminiModels.forEach { model ->
                                                FilterChip(
                                                    selected = settings.geminiModel == model,
                                                    onClick = { settings.geminiModel = model },
                                                    label = {
                                                        Text(
                                                            text = model,
                                                            fontSize = 11.sp,
                                                            maxLines = 1,
                                                            softWrap = false,
                                                            overflow = TextOverflow.Ellipsis,
                                                        )
                                                    },
                                                    trailingIcon = {
                                                        Icon(
                                                            imageVector = Icons.Default.Close,
                                                            contentDescription = "Remove $model from the quick selector",
                                                            modifier = Modifier
                                                                .size(18.dp)
                                                                .clickable { settings.removeGeminiModel(model) },
                                                        )
                                                    },
                                                )
                                            }
                                        }
                                    }

                                    Spacer(modifier = Modifier.height(10.dp))

                                    SettingChips(
                                        label = "Thinking",
                                        options = TranslatorSettings.THINKING_LEVELS,
                                        selected = settings.thinkingLevel,
                                        onSelect = { settings.thinkingLevel = it },
                                    )

                                    Spacer(modifier = Modifier.height(10.dp))

                                    PromptEditor(
                                        title = "System instructions",
                                        value = if (settings.visionCoordinateRuler) {
                                            settings.geminiRulerSystemPrompt
                                        } else {
                                            settings.geminiSystemPrompt
                                        },
                                        onValueChange = {
                                            if (settings.visionCoordinateRuler) {
                                                settings.geminiRulerSystemPrompt = it
                                            } else {
                                                settings.geminiSystemPrompt = it
                                            }
                                        },
                                        defaultValue = if (settings.visionCoordinateRuler) {
                                            TranslatorSettings.DEFAULT_RULER_SYSTEM_PROMPT
                                        } else {
                                            TranslatorSettings.DEFAULT_SYSTEM_PROMPT
                                        },
                                        fieldLabel = if (settings.visionCoordinateRuler) {
                                            "Translator rules (system prompt) - Ruler enabled"
                                        } else {
                                            "Translator rules (system prompt)"
                                        },
                                        hint = "💡 Sent as the system prompt; the image goes as the user turn. " +
                                            "This is where pronouns and per-panel gender, leaving signs untranslated " +
                                            "and the REJECT live.",
                                        minLines = 5,
                                    )

                                    Spacer(modifier = Modifier.height(4.dp))

                                    PromptEditor(
                                        title = "User instructions",
                                        value = settings.geminiUserPrompt,
                                        onValueChange = { settings.geminiUserPrompt = it },
                                        defaultValue = TranslatorSettings.DEFAULT_USER_PROMPT,
                                        fieldLabel = "Additional instructions (user prompt)",
                                        placeholder = "e.g. Keep the -san and -kun honorifics; never use formal speech.",
                                        hint = "💡 Sent in the user turn, along with the page and the task. " +
                                            "Use it for one-off tweaks (tone, names, terms) without touching the system rules.",
                                        minLines = 3,
                                    )

                                    Spacer(modifier = Modifier.height(10.dp))

                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                isTestingKey = true
                                                testResult = null
                                                val res = PageTranslator.testGeminiConnection(
                                                    apiKeys = settings.getGeminiApiKeys(),
                                                    model = settings.geminiModel,
                                                )
                                                isTestingKey = false
                                                res.onSuccess {
                                                    isTestSuccess = true
                                                    testResult = it
                                                }.onFailure {
                                                    isTestSuccess = false
                                                    testResult = it.message
                                                }
                                            }
                                        },
                                        enabled = !isTestingKey && keys.isNotEmpty(),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        if (isTestingKey) {
                                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Text("Testing connection…")
                                        } else {
                                            Icon(
                                                imageVector = Icons.Default.Check,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Text("Test API keys")
                                        }
                                    }

                                    testResult?.let { msg ->
                                        Spacer(modifier = Modifier.height(6.dp))
                                        Text(
                                            text = msg,
                                            fontSize = 11.sp,
                                            color = if (isTestSuccess) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.error
                                            },
                                        )
                                    }
                                }
                            }
                        } else {
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    SettingSwitch(
                                        title = "Use as main translator",
                                        subtitle = "Enabling this will disable Gemini AI.",
                                        checked = settings.othersAiUseAsMain,
                                        onCheckedChange = { settings.othersAiUseAsMain = it },
                                    )

                                    Spacer(modifier = Modifier.height(4.dp))

                                    SettingSwitch(
                                        title = "Allow fallback on models",
                                        subtitle = "If an image is rejected by the first model,  it will retry to the next one and so.",
                                        checked = settings.othersAiAllowModelFallback,
                                        onCheckedChange = { settings.othersAiAllowModelFallback = it },
                                    )

                                    if (!settings.othersAiUseAsMain) {
                                        Spacer(modifier = Modifier.height(4.dp))
                                        SettingSwitch(
                                            title = "Use as fallback",
                                            subtitle = "Models here will be used when image is rejected by Gemini",
                                            checked = settings.othersAiUseAsFallback,
                                            onCheckedChange = { settings.othersAiUseAsFallback = it },
                                        )
                                    }

                                    Spacer(modifier = Modifier.height(10.dp))

                                    Text(
                                        text = "Base URL:",
                                        fontWeight = FontWeight.SemiBold,
                                        style = MaterialTheme.typography.bodySmall,
                                    )

                                    Spacer(modifier = Modifier.height(6.dp))

                                    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                                        val dynamicSp = (maxWidth.value / 34f).coerceIn(8.5f, 11f).sp
                                        OutlinedTextField(
                                            value = settings.othersAiBaseUrl,
                                            onValueChange = { settings.othersAiBaseUrl = it.trim() },
                                            placeholder = {
                                                Text(
                                                    text = "OpenAI URLs only allowed · https://*.com/v1",
                                                    fontStyle = FontStyle.Italic,
                                                    fontSize = dynamicSp,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                                    maxLines = 1,
                                                    softWrap = false,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            },
                                            modifier = Modifier.fillMaxWidth(),
                                            singleLine = true,
                                        )
                                    }

                                    Spacer(modifier = Modifier.height(10.dp))

                                    Text(
                                        text = "API keys:",
                                        fontWeight = FontWeight.SemiBold,
                                        style = MaterialTheme.typography.bodySmall,
                                    )

                                    Spacer(modifier = Modifier.height(6.dp))

                                    val othersApiKeys = remember {
                                        mutableStateListOf<String>().apply {
                                            addAll(settings.getOthersAiApiKeys().ifEmpty { listOf("") })
                                        }
                                    }
                                    var revealedOthersKey by remember { mutableStateOf(-1) }
                                    val publishOthersKeys = {
                                        settings.othersAiApiKeysRaw = othersApiKeys
                                            .map { it.trim() }
                                            .filter { it.isNotEmpty() }
                                            .joinToString("\n")
                                        othersTestResult = null
                                    }

                                    othersApiKeys.forEachIndexed { index, key ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = "${index + 1}",
                                                modifier = Modifier.width(26.dp),
                                                textAlign = TextAlign.Center,
                                                fontWeight = FontWeight.SemiBold,
                                                style = MaterialTheme.typography.bodySmall,
                                            )
                                            OutlinedTextField(
                                                value = key,
                                                onValueChange = { value ->
                                                    val parts = value
                                                        .split('\n', '\r', ',', ';')
                                                        .map { it.trim() }
                                                        .filter { it.isNotEmpty() }
                                                    if (parts.size > 1) {
                                                        othersApiKeys[index] = parts.first()
                                                        othersApiKeys.addAll(index + 1, parts.drop(1))
                                                    } else {
                                                        othersApiKeys[index] = value.filterNot { it == '\n' || it == '\r' }
                                                    }
                                                    publishOthersKeys()
                                                },
                                                modifier = Modifier.weight(1f),
                                                singleLine = true,
                                                placeholder = { Text("AIzaSy... / sk-...") },
                                                visualTransformation = if (revealedOthersKey == index) {
                                                    VisualTransformation.None
                                                } else {
                                                    PasswordVisualTransformation()
                                                },
                                                trailingIcon = {
                                                    IconButton(
                                                        onClick = {
                                                            revealedOthersKey = if (revealedOthersKey == index) -1 else index
                                                        },
                                                    ) {
                                                        Icon(
                                                            imageVector = if (revealedOthersKey == index) {
                                                                Icons.Filled.VisibilityOff
                                                            } else {
                                                                Icons.Filled.Visibility
                                                            },
                                                            contentDescription = if (revealedOthersKey == index) {
                                                                "Hide key"
                                                            } else {
                                                                "Show key"
                                                            },
                                                        )
                                                    }
                                                },
                                            )
                                            IconButton(
                                                onClick = {
                                                    if (othersApiKeys.size == 1) {
                                                        othersApiKeys[0] = ""
                                                    } else {
                                                        othersApiKeys.removeAt(index)
                                                    }
                                                    revealedOthersKey = -1
                                                    publishOthersKeys()
                                                },
                                            ) {
                                                Icon(
                                                    Icons.Filled.Close,
                                                    contentDescription = "Remove key ${index + 1}",
                                                )
                                            }
                                        }
                                    }

                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = 26.dp, end = 48.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        IconButton(
                                            onClick = {
                                                othersApiKeys.add("")
                                                revealedOthersKey = -1
                                                publishOthersKeys()
                                            },
                                        ) {
                                            Icon(Icons.Filled.Add, contentDescription = "Add another key")
                                        }
                                    }

                                    Text(
                                        text = "API keys work in parallel, so translation is faster.",
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )

                                    Spacer(modifier = Modifier.height(10.dp))

                                    Text(
                                        text = "AI model:",
                                        fontWeight = FontWeight.SemiBold,
                                        style = MaterialTheme.typography.bodySmall,
                                    )

                                    var newOthersModelInput by remember { mutableStateOf("") }

                                    OutlinedTextField(
                                        value = newOthersModelInput,
                                        onValueChange = { newOthersModelInput = it.trim() },
                                        label = { Text("Model ID") },
                                        placeholder = { Text("e.g. gpt-4o, claude-3-5-sonnet") },
                                        modifier = Modifier.fillMaxWidth(),
                                        singleLine = true,
                                        trailingIcon = {
                                            IconButton(
                                                onClick = {
                                                    if (newOthersModelInput.isNotBlank()) {
                                                        settings.addOthersAiModel(newOthersModelInput)
                                                        newOthersModelInput = ""
                                                    }
                                                },
                                                enabled = newOthersModelInput.isNotBlank(),
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.Add,
                                                    contentDescription = "Add to the list",
                                                    modifier = Modifier.size(20.dp),
                                                )
                                            }
                                        },
                                    )

                                    Spacer(modifier = Modifier.height(6.dp))

                                    if (settings.othersAiModels.isEmpty()) {
                                        Text(
                                            text = "No models added: type a model ID and tap + to add it.",
                                            fontSize = 11.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    } else {
                                        Column(
                                            verticalArrangement = Arrangement.spacedBy(4.dp),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            settings.othersAiModels.forEachIndexed { index, model ->
                                                var dragOffsetY by remember { mutableFloatStateOf(0f) }
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .background(
                                                            color = if (index == 0) {
                                                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                                                            } else {
                                                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                                                            },
                                                            shape = RoundedCornerShape(8.dp),
                                                        )
                                                        .border(
                                                            width = 1.dp,
                                                            color = if (index == 0) {
                                                                MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                                                            } else {
                                                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                                                            },
                                                            shape = RoundedCornerShape(8.dp),
                                                        )
                                                        .padding(horizontal = 8.dp, vertical = 6.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Default.DragIndicator,
                                                        contentDescription = "Drag to reorder",
                                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        modifier = Modifier
                                                            .size(24.dp)
                                                            .pointerInput(index, settings.othersAiModels.size) {
                                                                detectVerticalDragGestures(
                                                                    onDragStart = { dragOffsetY = 0f },
                                                                    onDragEnd = { dragOffsetY = 0f },
                                                                    onDragCancel = { dragOffsetY = 0f },
                                                                    onVerticalDrag = { change, dragAmount ->
                                                                        change.consume()
                                                                        dragOffsetY += dragAmount
                                                                        val threshold = 36.dp.toPx()
                                                                        if (dragOffsetY > threshold && index < settings.othersAiModels.size - 1) {
                                                                            settings.moveOthersAiModel(index, index + 1)
                                                                            dragOffsetY = 0f
                                                                        } else if (dragOffsetY < -threshold && index > 0) {
                                                                            settings.moveOthersAiModel(index, index - 1)
                                                                            dragOffsetY = 0f
                                                                        }
                                                                    },
                                                                )
                                                            },
                                                    )

                                                    Spacer(modifier = Modifier.width(6.dp))

                                                    Row(
                                                        modifier = Modifier.weight(1f),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                    ) {
                                                        Text(
                                                            text = model,
                                                            fontSize = 12.sp,
                                                            fontWeight = if (index == 0) FontWeight.SemiBold else FontWeight.Normal,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                            modifier = Modifier.weight(1f),
                                                        )
                                                        IconButton(
                                                            onClick = { settings.removeOthersAiModel(model) },
                                                            modifier = Modifier.size(24.dp),
                                                        ) {
                                                            Icon(
                                                                imageVector = Icons.Default.Close,
                                                                contentDescription = "Remove $model",
                                                                modifier = Modifier.size(16.dp),
                                                            )
                                                        }
                                                    }

                                                    Spacer(modifier = Modifier.width(8.dp))

                                                    Surface(
                                                        shape = CircleShape,
                                                        color = if (index == 0) {
                                                            MaterialTheme.colorScheme.primary
                                                        } else {
                                                            MaterialTheme.colorScheme.secondaryContainer
                                                        },
                                                        modifier = Modifier.size(24.dp),
                                                    ) {
                                                        Box(contentAlignment = Alignment.Center) {
                                                            Text(
                                                                text = "#${index + 1}",
                                                                fontSize = 10.sp,
                                                                fontWeight = FontWeight.Bold,
                                                                color = if (index == 0) {
                                                                    MaterialTheme.colorScheme.onPrimary
                                                                } else {
                                                                    MaterialTheme.colorScheme.onSecondaryContainer
                                                                },
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    Spacer(modifier = Modifier.height(10.dp))

                                    SettingChips(
                                        label = "Thinking",
                                        options = TranslatorSettings.THINKING_LEVELS,
                                        selected = settings.othersAiThinkingLevel,
                                        onSelect = { settings.othersAiThinkingLevel = it },
                                    )

                                    Spacer(modifier = Modifier.height(10.dp))

                                    PromptEditor(
                                        title = "System instructions",
                                        value = if (settings.visionCoordinateRuler) {
                                            settings.othersAiRulerSystemPrompt
                                        } else {
                                            settings.othersAiSystemPrompt
                                        },
                                        onValueChange = {
                                            if (settings.visionCoordinateRuler) {
                                                settings.othersAiRulerSystemPrompt = it
                                            } else {
                                                settings.othersAiSystemPrompt = it
                                            }
                                        },
                                        defaultValue = if (settings.visionCoordinateRuler) {
                                            TranslatorSettings.DEFAULT_RULER_SYSTEM_PROMPT
                                        } else {
                                            TranslatorSettings.DEFAULT_SYSTEM_PROMPT
                                        },
                                        fieldLabel = if (settings.visionCoordinateRuler) {
                                            "Translator rules (system prompt) - Ruler enabled"
                                        } else {
                                            "Translator rules (system prompt)"
                                        },
                                        hint = "💡 Sent as the system prompt; the image goes as the user turn. " +
                                            "This is where pronouns and per-panel gender, leaving signs untranslated " +
                                            "and the REJECT live.",
                                        minLines = 5,
                                    )

                                    Spacer(modifier = Modifier.height(4.dp))

                                    PromptEditor(
                                        title = "User instructions",
                                        value = settings.othersAiUserPrompt,
                                        onValueChange = { settings.othersAiUserPrompt = it },
                                        defaultValue = TranslatorSettings.DEFAULT_USER_PROMPT,
                                        fieldLabel = "Additional instructions (user prompt)",
                                        placeholder = "e.g. Keep the -san and -kun honorifics; never use formal speech.",
                                        hint = "💡 Sent in the user turn, along with the page and the task. " +
                                            "Use it for one-off tweaks (tone, names, terms) without touching the system rules.",
                                        minLines = 3,
                                    )

                                    Spacer(modifier = Modifier.height(10.dp))

                                    val currentOthersKeys = settings.getOthersAiApiKeys()
                                    val testModel = settings.othersAiModel.ifBlank { settings.othersAiModels.firstOrNull().orEmpty() }
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                isTestingOthersKey = true
                                                othersTestResult = null
                                                val res = PageTranslator.testOpenAiConnection(
                                                    baseUrl = settings.othersAiBaseUrl,
                                                    apiKeys = settings.getOthersAiApiKeys(),
                                                    model = testModel,
                                                )
                                                isTestingOthersKey = false
                                                res.onSuccess {
                                                    isOthersTestSuccess = true
                                                    othersTestResult = it
                                                }.onFailure {
                                                    isOthersTestSuccess = false
                                                    othersTestResult = it.message
                                                }
                                            }
                                        },
                                        enabled = !isTestingOthersKey && currentOthersKeys.isNotEmpty() && settings.othersAiBaseUrl.isNotBlank() && testModel.isNotBlank(),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        if (isTestingOthersKey) {
                                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Text("Testing connection…")
                                        } else {
                                            Icon(
                                                imageVector = Icons.Default.Check,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Text("Test API keys")
                                        }
                                    }

                                    othersTestResult?.let { msg ->
                                        Spacer(modifier = Modifier.height(6.dp))
                                        Text(
                                            text = msg,
                                            fontSize = 11.sp,
                                            color = if (isOthersTestSuccess) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.error
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                AnimatedVisibility(visible = openSection == SECTION_OCR) {
                    Column {
                        SectionTitle("Google OCR")

                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            ),
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text(
                                    text = "Google OCR (Japanese)",
                                    fontWeight = FontWeight.Bold,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = if (settings.ocrModelDownloaded) {
                                        "Status: Ready (Installed)"
                                    } else {
                                        "Status: Not downloaded (~10 MB)"
                                    },
                                    fontSize = 11.sp,
                                    color = if (settings.ocrModelDownloaded) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                                Spacer(modifier = Modifier.height(10.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                isDownloadingModel = true
                                                downloadError = null
                                                downloadProgress = 0
                                                val res = OcrManager.downloadModule(context) { progress ->
                                                    downloadProgress = progress
                                                }
                                                isDownloadingModel = false
                                                res.onSuccess {
                                                    settings.ocrModelDownloaded = true
                                                }.onFailure { e ->
                                                    downloadError = e.message ?: "Download failed"
                                                }
                                            }
                                        },
                                        enabled = !isDownloadingModel,
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        if (isDownloadingModel) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(16.dp),
                                                strokeWidth = 2.dp,
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(
                                                text = if (downloadProgress > 0) "$downloadProgress%" else "Downloading…",
                                                fontSize = 11.sp,
                                            )
                                        } else {
                                            Icon(
                                                imageVector = Icons.Default.Download,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp),
                                            )
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Text(
                                                text = if (settings.ocrModelDownloaded) "Redownload" else "Download model",
                                                fontSize = 11.sp,
                                            )
                                        }
                                    }

                                    OutlinedButton(
                                        onClick = {
                                            OcrManager.deleteModule(context)
                                            settings.ocrModelDownloaded = false
                                            settings.ocrFallbackEnabled = false
                                        },
                                        enabled = settings.ocrModelDownloaded && !isDownloadingModel,
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Delete,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(
                                            text = "Delete model",
                                            fontSize = 11.sp,
                                        )
                                    }
                                }

                                downloadError?.let { err ->
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(
                                        text = err,
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        SettingSwitch(
                            title = "Use as fallback",
                            subtitle = if (settings.othersAiUseAsMain) {
                                "When the model rejects an image, recognize Japanese text on-device with Google OCR and translate only the text"
                            } else {
                                "When Gemini rejects an image, recognize Japanese text on-device with Google OCR and translate only the text"
                            },
                            checked = settings.ocrFallbackEnabled && settings.ocrModelDownloaded,
                            onCheckedChange = { settings.ocrFallbackEnabled = it },
                            enabled = settings.ocrModelDownloaded,
                        )

                        Spacer(modifier = Modifier.height(4.dp))

                        SettingSwitch(
                            title = if (settings.othersAiUseAsMain) {
                                "Use Gemini for rejected text by Others AI"
                            } else {
                                "Use Others AI for rejected text by Gemini"
                            },
                            subtitle = if (settings.othersAiUseAsMain) {
                                "If the model rejects the extracted text, use the model selected in Gemini to translate it"
                            } else {
                                "If Gemini rejects the extracted text, use the model selected in Others AI to translate it"
                            },
                            checked = settings.ocrUseOthersAiForRejectedText,
                            onCheckedChange = { settings.ocrUseOthersAiForRejectedText = it },
                            enabled = settings.ocrFallbackEnabled && settings.ocrModelDownloaded,
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        PromptEditor(
                            title = "System prompt",
                            value = settings.ocrSystemPrompt,
                            onValueChange = { settings.ocrSystemPrompt = it },
                            defaultValue = TranslatorSettings.DEFAULT_OCR_SYSTEM_PROMPT,
                            fieldLabel = "Translator rules (system prompt)",
                            hint = "💡 Sent as the system prompt for text-only OCR translation. Formats input text into output language.",
                            minLines = 5,
                        )

                        Spacer(modifier = Modifier.height(4.dp))

                        PromptEditor(
                            title = "User prompt",
                            value = settings.ocrUserPrompt,
                            onValueChange = { settings.ocrUserPrompt = it },
                            defaultValue = "",
                            fieldLabel = "Additional instructions (user prompt)",
                            placeholder = "e.g. Keep honorifics; translate informal speech concisely.",
                            hint = "💡 Sent along with the extracted text blocks for one-off tweaks.",
                            minLines = 3,
                        )
                    }
                }

                AnimatedVisibility(visible = openSection == SECTION_STYLE) {
                    Column {
                        SectionTitle("Balloon style")

                        SettingChips(
                            label = "Orientation",
                            options = listOf(
                                "Vertical" to TranslatorSettings.ORIENTATION_VERTICAL,
                                "Horizontal" to TranslatorSettings.ORIENTATION_HORIZONTAL,
                                "Auto" to TranslatorSettings.ORIENTATION_AUTO,
                            ),
                            selected = settings.bubbleOrientation,
                            onSelect = { settings.bubbleOrientation = it },
                        )

                        SettingChips(
                            label = "Shape",
                            options = listOf(
                                "Oval" to TranslatorSettings.SHAPE_OVAL,
                                "Rectangle" to TranslatorSettings.SHAPE_ROUNDED,
                                "Borderless" to TranslatorSettings.SHAPE_BORDERLESS,
                            ),
                            selected = settings.bubbleShape,
                            onSelect = { settings.bubbleShape = it },
                        )

                        SettingChips(
                            label = "Text background",
                            options = listOf(
                                "White balloon" to TranslatorSettings.STYLE_FILL,
                                "Outline only" to TranslatorSettings.STYLE_OUTLINE,
                            ),
                            selected = settings.bubbleStyle,
                            onSelect = { settings.bubbleStyle = it },
                        )
                        Text(
                            text = if (settings.bubbleStyle == TranslatorSettings.STYLE_OUTLINE) {
                                "No balloon: black letters with a thick white outline."
                            } else {
                                "Classic white balloon with the text in black on top."
                            },
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        if (settings.bubbleStyle == TranslatorSettings.STYLE_OUTLINE) {
                            SettingSlider(
                                label = "Outline: ${"%.1f".format(settings.outlineWidth)}dp",
                                value = settings.outlineWidth,
                                valueRange = 1f..8f,
                                onValueChange = { settings.outlineWidth = it },
                            )
                        }

                        SettingChips(
                            label = "Padding",
                            options = listOf(
                                "Compact" to TranslatorSettings.PADDING_COMPACT,
                                "Normal" to TranslatorSettings.PADDING_NORMAL,
                                "Spacious" to TranslatorSettings.PADDING_SPACIOUS,
                            ),
                            selected = settings.bubblePadding,
                            onSelect = { settings.bubblePadding = it },
                        )

                        SettingSwitch(
                            title = "Manga uppercase",
                            subtitle = "ALL-CAPS text, like official print releases",
                            checked = settings.uppercaseScanlation,
                            onCheckedChange = { settings.uppercaseScanlation = it },
                        )

                        SettingSwitch(
                            title = "Show sound effects (SFX)",
                            subtitle = "The AI still returns them and they stay saved; turning this off only " +
                                "hides them, without translating the page again.",
                            checked = settings.showSfx,
                            onCheckedChange = { settings.showSfx = it },
                        )

                        val borderLabel = if (settings.borderThickness <= 0.05f) {
                            "none"
                        } else {
                            "${"%.1f".format(settings.borderThickness)}dp"
                        }
                        SettingSlider(
                            label = "Border: $borderLabel",
                            value = settings.borderThickness,
                            valueRange = 0f..3.0f,
                            onValueChange = { settings.borderThickness = it },
                        )
                        SettingSlider(
                            label = "Balloon: ${"%.2f".format(settings.globalBubbleScale)}x",
                            value = settings.globalBubbleScale,
                            valueRange = 0.7f..1.8f,
                            onValueChange = { settings.globalBubbleScale = it },
                        )
                        SettingSlider(
                            label = "Opacity: ${(settings.bubbleOpacity * 100).toInt()}%",
                            value = settings.bubbleOpacity,
                            valueRange = 0.5f..1.0f,
                            onValueChange = { settings.bubbleOpacity = it },
                        )
                    }
                }

                AnimatedVisibility(visible = openSection == SECTION_FIT) {
                    Column {
                        SectionTitle("Text fit")

                        SettingSlider(
                            label = "Font: ${"%.1f".format(settings.standardFontSizeSp)} sp",
                            value = settings.standardFontSizeSp,
                            valueRange = 6f..24f,
                            onValueChange = { settings.standardFontSizeSp = it },
                        )
                        Text(
                            text = "A single size for every balloon. The AI only measures where the text goes; " +
                                "if it does not fit, the box widens and the letters shrink instead of being cut.",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        Spacer(modifier = Modifier.height(4.dp))

                        SettingSwitch(
                            title = "Touch manipulation mode",
                            subtitle = "Drag with one finger to move the text. Its size is fixed by the settings above.",
                            checked = settings.isManipulationMode,
                            onCheckedChange = { settings.isManipulationMode = it },
                        )

                        Spacer(modifier = Modifier.height(4.dp))

                        SettingSwitch(
                            title = "Anti-overlap",
                            subtitle = "Pushes apart texts that land on top of each other, including the ones measured by the AI",
                            checked = settings.preventCollisions,
                            onCheckedChange = { settings.preventCollisions = it },
                        )
                        if (settings.preventCollisions) {
                            SettingSlider(
                                label = if (settings.collisionGap < 0.5f) {
                                    "Gap: touching"
                                } else {
                                    "Gap: ${settings.collisionGap.toInt()}dp"
                                },
                                value = settings.collisionGap,
                                valueRange = 0f..24f,
                                onValueChange = { settings.collisionGap = it },
                            )
                            SettingSlider(
                                label = "Iterations: ${settings.collisionIterations}",
                                value = settings.collisionIterations.toFloat(),
                                valueRange = 10f..80f,
                                onValueChange = { settings.collisionIterations = it.toInt() },
                            )
                            SettingSlider(
                                label = "Shift: ${(settings.maxCollisionShiftRatio * 100).toInt()}%",
                                value = settings.maxCollisionShiftRatio,
                                valueRange = 0.10f..0.60f,
                                onValueChange = { settings.maxCollisionShiftRatio = it },
                            )
                        }
                    }
                }

                AnimatedVisibility(visible = openSection == SECTION_CACHE) {
                    Column {
                        SectionTitle("Translation cache")

                        val stats = remember(cacheStamp) { TranslationCache.stats() }
                        val pageLabel = pageWord(stats.pages)
                        val pronoun = if (stats.pages == 1) "it" else "they"
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "${stats.pages} $pageLabel translated",
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = formatBytes(stats.bytes),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        if (!stats.lastLoadError.isNullOrBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "Cache load error: ${stats.lastLoadError}",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        if (!stats.lastSaveError.isNullOrBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "Cache save error: ${stats.lastSaveError}",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        if (confirmClearCache) {
                            Text(
                                text = "The ${stats.pages} translated $pageLabel will be deleted; " +
                                    "$pronoun will have to be translated again.",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.error,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        TranslationCache.clearAll()
                                        confirmClearCache = false
                                        cacheStamp++
                                    },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("Confirm")
                                }
                                OutlinedButton(
                                    onClick = { confirmClearCache = false },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("Cancel")
                                }
                            }
                        } else {
                            OutlinedButton(
                                onClick = { confirmClearCache = true },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("Clear cache")
                            }
                        }
                    }
                }

                AnimatedVisibility(visible = openSection == SECTION_PRELOAD) {
                    Column {
                        SectionTitle("Pre-translation settings")

                        Text(
                            text = "Set how many preloaded pages to translate.",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        Spacer(modifier = Modifier.height(8.dp))

                        SettingSwitch(
                            title = "Single API batch",
                            subtitle = "Translate in parallel using the same API in the main translator",
                            checked = settings.singleApiBatch,
                            onCheckedChange = { settings.singleApiBatch = it },
                        )

                        Spacer(modifier = Modifier.height(8.dp))

                        if (batchLimit > 1) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "Batch: ${settings.batchSize}",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.width(90.dp),
                                )
                                Slider(
                                    value = settings.batchSize.coerceAtMost(batchLimit).toFloat(),
                                    onValueChange = { settings.batchSize = it.toInt().coerceIn(1, batchLimit) },
                                    valueRange = 1f..batchLimit.toFloat(),
                                    steps = (batchLimit - 2).coerceAtLeast(0),
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }

                AnimatedVisibility(visible = openSection == SECTION_DEBUG) {
                    var copiedDebug by remember { mutableStateOf(false) }
                    Column {
                        SectionTitle("Placement debugger")

                        SettingSwitch(
                            title = "Visual debug overlay",
                            subtitle = "Red = raw AI/OCR box, Cyan = final rendered box, Yellow line = shift applied by app",
                            checked = settings.debugMode,
                            onCheckedChange = { settings.debugMode = it },
                        )

                        Spacer(modifier = Modifier.height(8.dp))

                        if (translation == null) {
                            Text(
                                text = "No translation on this page yet. Translate the page to inspect boxes and raw AI output.",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            val debugReport = remember(translation, layoutDebug, settings.bubbleStyle, settings.preventCollisions) {
                                buildDebugReport(translation, layoutDebug, settings)
                            }
                            OutlinedButton(
                                onClick = {
                                    with(context) { addTextToClipboard(debugReport) }
                                    copiedDebug = true
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(if (copiedDebug) "Copied debug report" else "Copy debug report")
                            }

                            Spacer(modifier = Modifier.height(8.dp))

                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = debugReport,
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                    lineHeight = 13.sp,
                                    modifier = Modifier
                                        .padding(8.dp)
                                        .height(220.dp)
                                        .verticalScroll(rememberScrollState()),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
            ) {
                Text("Done")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onCancel,
            ) {
                Text("Cancel")
            }
        },
    )
}

private fun nextSection(current: String?, section: String): String? = if (current == section) null else section

private fun pageWord(count: Int): String = if (count == 1) "page" else "pages"

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1024f / 1024f)
    bytes >= 1024 -> "%.0f KB".format(bytes / 1024f)
    else -> "$bytes B"
}

@Composable
private fun CategoryChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) = FilterChip(
    selected = selected,
    onClick = onClick,
    label = { Text(label, fontSize = 12.sp) },
)

@Composable
private fun SectionTitle(title: String) {
    Spacer(modifier = Modifier.height(10.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(10.dp))
    Text(
        text = title,
        fontWeight = FontWeight.Bold,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
    )
    Spacer(modifier = Modifier.height(6.dp))
}

/**
 * Collapsed prompt field: the instructions are long, so they stay folded until
 * the user opens them. "Restablecer" is always reachable from the header.
 */
@Composable
private fun PromptEditor(
    title: String,
    value: String,
    onValueChange: (String) -> Unit,
    defaultValue: String,
    fieldLabel: String,
    hint: String,
    minLines: Int,
    placeholder: String = "",
) {
    var expanded by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(
            onClick = { expanded = !expanded },
            modifier = Modifier.weight(1f),
        ) {
            Icon(
                imageVector = Icons.Default.ExpandMore,
                contentDescription = null,
                modifier = Modifier
                    .size(18.dp)
                    .rotate(if (expanded) 180f else 0f),
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = "$title:",
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Start,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
        TextButton(onClick = { onValueChange(defaultValue) }) {
            Text("Reset", fontSize = 11.sp)
        }
    }
    AnimatedVisibility(visible = expanded) {
        Column {
            OutlinedTextField(
                value = value,
                onValueChange = onValueChange,
                label = { Text(fieldLabel) },
                placeholder = { Text(placeholder) },
                modifier = Modifier.fillMaxWidth(),
                minLines = minLines,
                maxLines = 14,
            )
            Text(
                text = hint,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SettingChips(
    label: String,
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    Text(
        text = "$label:",
        fontWeight = FontWeight.SemiBold,
        style = MaterialTheme.typography.bodySmall,
    )
    Spacer(modifier = Modifier.height(4.dp))
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        options.forEach { (text, value) ->
            FilterChip(
                selected = selected == value,
                onClick = { onSelect(value) },
                label = { Text(text, fontSize = 11.sp) },
            )
        }
    }
    Spacer(modifier = Modifier.height(8.dp))
}

@Composable
private fun TranslationStatusCard(
    status: TranslationStatus,
    translation: PageTranslation?,
    settings: TranslatorSettings,
) {
    val context = LocalContext.current
    val container = when (status) {
        is TranslationStatus.Failed -> MaterialTheme.colorScheme.errorContainer
        TranslationStatus.Done -> MaterialTheme.colorScheme.secondaryContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val content = when (status) {
        is TranslationStatus.Failed -> MaterialTheme.colorScheme.onErrorContainer
        TranslationStatus.Done -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val title = when (status) {
        TranslationStatus.Idle -> "Not translated"
        TranslationStatus.WaitingForPage -> "Preparing the page"
        TranslationStatus.ReadingPage -> "AI is reading the page"
        TranslationStatus.Done -> "Translation ready"
        is TranslationStatus.Failed -> "Translation failed"
    }
    val detail = when (status) {
        TranslationStatus.Idle -> "This page has not been translated yet."
        TranslationStatus.WaitingForPage -> "Waiting for the image to download and decode."
        TranslationStatus.ReadingPage -> if (settings.othersAiUseAsMain) "Others AI is translating" else "Gemini is translating"
        TranslationStatus.Done -> translation?.let { page ->
            val seconds = page.translateDurationMs / 1000.0
            val timeStr = "${String.format(Locale.US, "%.1f", seconds)}s."
            val isOcr = page.fallbackType == PageTranslation.FALLBACK_OCR ||
                page.engineName.contains("OCR", ignoreCase = true)
            val isGeminiFallback = page.fallbackType == PageTranslation.FALLBACK_GEMINI
            val isOtherAiFallback = page.fallbackType == PageTranslation.FALLBACK_OTHER_AI

            val engineLabel = when {
                isGeminiFallback -> "Gemini fallback used."
                isOcr -> "OCR fallback used."
                page.modelNumber != null -> "Others AI #${page.modelNumber} used."
                isOtherAiFallback -> "Others AI fallback used."
                page.engineName.contains("Others AI", ignoreCase = true) -> "Others AI used."
                else -> "Gemini used."
            }

            val baseMessage = "$engineLabel Took $timeStr"
            if (page.bubbles.isEmpty()) {
                "$baseMessage No text was found on this page."
            } else {
                baseMessage
            }
        } ?: "Page translated."
        is TranslationStatus.Failed -> status.message
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = container, contentColor = content),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (status) {
                TranslationStatus.WaitingForPage,
                TranslationStatus.ReadingPage,
                -> CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                )
                TranslationStatus.Done -> Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                is TranslationStatus.Failed -> Icon(
                    imageVector = Icons.Filled.Warning,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                TranslationStatus.Idle -> Icon(
                    imageVector = Icons.Filled.Translate,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                )
                Text(
                    text = detail,
                    fontSize = 11.sp,
                )
                // The API reply stays here verbatim, also after the banner was
                // closed while reading: this is the only place it is kept.
                val rawResponse = (status as? TranslationStatus.Failed)
                    ?.rawResponse
                    ?.takeIf { it.isNotBlank() }
                if (rawResponse != null) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Card(
                        modifier = Modifier.fillMaxWidth().height(160.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f),
                        ),
                    ) {
                        Text(
                            text = rawResponse,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 9.sp,
                            lineHeight = 12.sp,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(8.dp)
                                .verticalScroll(rememberScrollState()),
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedButton(
                        onClick = { with(context) { addTextToClipboard(rawResponse) } },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Copy error text")
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingSwitch(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                },
            )
            Text(
                text = subtitle,
                fontSize = 11.sp,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                },
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
        )
    }
}

@Composable
private fun SettingSlider(
    label: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    onValueChange: (Float) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.width(178.dp),
        )
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            steps = steps,
            modifier = Modifier.weight(1f),
        )
    }
}

private fun buildDebugReport(
    translation: PageTranslation,
    layoutDebug: PageLayoutDebugSnapshot?,
    settings: TranslatorSettings,
): String = buildString {
    appendLine("=== TRANSLATION DEBUG REPORT ===")
    appendLine("pageIndex: ${translation.pageIndex}")
    appendLine("engine: ${translation.engineName} (fallback=${translation.fallbackType ?: "none"})")
    appendLine("coordScale: ${translation.coordScaleInfo ?: "unknown/cached"}")
    appendLine("translationBitmap: ${translation.bitmapWidth}x${translation.bitmapHeight} (sent=${translation.sentWidth}x${translation.sentHeight})")
    appendLine("timingMs: total=${translation.totalDurationMs} ocr=${translation.ocrDurationMs} translate=${translation.translateDurationMs}")
    appendLine("settings: style=${settings.bubbleStyle} orient=${settings.bubbleOrientation} fontSp=${settings.standardFontSizeSp} preventCollisions=${settings.preventCollisions} maxShift=${settings.maxCollisionShiftRatio}")
    if (layoutDebug != null) {
        appendLine("renderedBitmap: ${layoutDebug.renderedBitmapWidth}x${layoutDebug.renderedBitmapHeight}")
        appendLine("container: ${layoutDebug.containerWidth.toInt()}x${layoutDebug.containerHeight.toInt()} fitMode=${layoutDebug.fitMode}")
        appendLine(
            "displayedRect: offset=(${layoutDebug.offsetX.toInt()},${layoutDebug.offsetY.toInt()}) " +
                "size=${layoutDebug.displayedWidth.toInt()}x${layoutDebug.displayedHeight.toInt()} " +
                "scale=(${"%.3f".format(Locale.US, layoutDebug.scaleX)},${"%.3f".format(Locale.US, layoutDebug.scaleY)})",
        )
    } else {
        appendLine("layoutDebug: not captured yet (enable Visual debug overlay and view page)")
    }
    appendLine()
    appendLine("--- BUBBLES (${translation.bubbles.size}) ---")
    val layoutById = layoutDebug?.bubbles?.associateBy { it.id }.orEmpty()
    for (b in translation.bubbles) {
        val ld = layoutById[b.id]
        append("#${b.id} ")
        append("rawBox=${b.rawBox ?: "n/a"} ")
        append("rect=(${b.boundingBox.left},${b.boundingBox.top},${b.boundingBox.right},${b.boundingBox.bottom}) ")
        append("sfx=${b.isSfx} exact=${b.exactBox}")
        if (ld != null) {
            append(
                " | rawScreen=(${ld.rawScreenLeft.toInt()},${ld.rawScreenTop.toInt()},${ld.rawScreenWidth.toInt()}x${ld.rawScreenHeight.toInt()}) " +
                    "finalScreen=(${ld.finalScreenLeft.toInt()},${ld.finalScreenTop.toInt()},${ld.finalScreenWidth.toInt()}x${ld.finalScreenHeight.toInt()}) " +
                    "shift=(${ld.shiftDx.toInt()},${ld.shiftDy.toInt()}) fontSp=${"%.1f".format(Locale.US, ld.fontSizeSp)}",
            )
        }
        appendLine()
        appendLine("  orig: ${b.originalText}")
        appendLine("  trans: ${b.translatedText}")
    }
    appendLine()
    appendLine("--- RAW MODEL RESPONSE ---")
    appendLine(translation.rawModelResponse ?: "Cached (re-translate page to capture raw AI reply)")
}
