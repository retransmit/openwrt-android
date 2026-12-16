package dev.openwrtmanager.app.ui.admin

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.openwrtmanager.app.admin.DiagResult
import dev.openwrtmanager.app.admin.DiagTool
import dev.openwrtmanager.app.admin.DiagnosticsGatewayProvider
import dev.openwrtmanager.app.admin.diagTarget
import dev.openwrtmanager.app.ui.kit.BannerCard
import dev.openwrtmanager.app.ui.kit.BannerTone
import dev.openwrtmanager.app.ui.theme.MonoFamily
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class DiagProblem { OFFLINE, INVALID, FAILED }

data class DiagnosticsUi(
    val tool: DiagTool = DiagTool.PING,
    val target: String = "",
    val running: Boolean = false,
    val result: DiagResult? = null,
    val problem: DiagProblem? = null,
)

@HiltViewModel
class DiagnosticsViewModel @Inject constructor(private val gateways: DiagnosticsGatewayProvider) : ViewModel() {
    private val _ui = MutableStateFlow(DiagnosticsUi())
    val ui: StateFlow<DiagnosticsUi> = _ui.asStateFlow()

    fun setTool(tool: DiagTool) = _ui.update { it.copy(tool = tool) }

    fun setTarget(text: String) = _ui.update { it.copy(target = text, problem = it.problem.takeIf { p -> p != DiagProblem.INVALID }) }

    /** Fills in a common check and runs it. */
    fun quick(tool: DiagTool, target: String) {
        _ui.update { it.copy(tool = tool, target = target) }
        run()
    }

    fun run() {
        val state = _ui.value
        if (state.running) return
        if (diagTarget(state.target) == null) {
            _ui.update { it.copy(problem = DiagProblem.INVALID) }
            return
        }
        val gateway = gateways.current() ?: run { _ui.update { it.copy(problem = DiagProblem.OFFLINE) }; return }
        _ui.update { it.copy(running = true, problem = null, result = null) }
        viewModelScope.launch {
            val result = try {
                gateway.run(state.tool, state.target)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            _ui.update {
                if (result == null) it.copy(running = false, problem = DiagProblem.FAILED) else it.copy(running = false, result = result)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(onBack: () -> Unit, viewModel: DiagnosticsViewModel = hiltViewModel()) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Diagnostics") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "Runs from the router, so it shows what the router itself can reach.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                val tools = listOf(DiagTool.PING to "Ping", DiagTool.TRACEROUTE to "Traceroute", DiagTool.LOOKUP to "Lookup")
                tools.forEachIndexed { index, (tool, label) ->
                    SegmentedButton(
                        selected = ui.tool == tool,
                        onClick = { viewModel.setTool(tool) },
                        shape = SegmentedButtonDefaults.itemShape(index, tools.size),
                        enabled = !ui.running,
                    ) { Text(label) }
                }
            }
            OutlinedTextField(
                value = ui.target,
                onValueChange = viewModel::setTarget,
                label = { Text("Address or name") },
                placeholder = { Text("1.1.1.1 or openwrt.org") },
                singleLine = true,
                isError = ui.problem == DiagProblem.INVALID,
                supportingText = if (ui.problem == DiagProblem.INVALID) {
                    { Text("Enter an IP address or a name such as openwrt.org.") }
                } else {
                    null
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onGo = { viewModel.run() }),
                enabled = !ui.running,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AssistChip(onClick = { viewModel.quick(DiagTool.PING, "1.1.1.1") }, label = { Text("Internet") }, enabled = !ui.running)
                AssistChip(onClick = { viewModel.quick(DiagTool.LOOKUP, "openwrt.org") }, label = { Text("Name lookup") }, enabled = !ui.running)
            }
            Button(onClick = viewModel::run, enabled = !ui.running && ui.target.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.PlayArrow, contentDescription = null)
                Text(if (ui.running) "Running" else "Run", Modifier.padding(start = 8.dp))
            }
            if (ui.running) LinearProgressIndicator(Modifier.fillMaxWidth())
            when (ui.problem) {
                DiagProblem.OFFLINE -> BannerCard(text = "Connect to a device on the Home tab first.", tone = BannerTone.INFO)
                DiagProblem.FAILED -> BannerCard(text = "The router did not answer. Check the connection and try again.", tone = BannerTone.ERROR)
                else -> Unit
            }
            ui.result?.let { result ->
                BannerCard(text = result.summary, tone = if (result.ok) BannerTone.INFO else BannerTone.WARNING)
                if (result.output.isNotEmpty()) {
                    Surface(
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surfaceContainerLowest,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            result.output,
                            fontFamily = MonoFamily,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            softWrap = false,
                            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(12.dp),
                        )
                    }
                }
            }
        }
    }
}
