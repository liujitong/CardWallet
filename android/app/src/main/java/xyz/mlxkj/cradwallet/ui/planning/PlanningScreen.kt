package xyz.mlxkj.cradwallet.ui.planning

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import xyz.mlxkj.cradwallet.data.planning.PlanningTarget

/** 同一份数据的两种看法：按紧急度看是待办，按日期看是日历。 */
enum class PlanningTab(val label: String, val key: String) {
    TODO("待办", "todo"),
    CALENDAR("日历", "calendar")
}

fun planningTabOf(key: String?): PlanningTab =
    PlanningTab.entries.firstOrNull { it.key == key } ?: PlanningTab.TODO

/**
 * 财务日程（原「待办中心」+「财务日历」合并）。
 *
 * 合并的原因很直接：两页的数据源本来就是同一个 [PlanningViewModel]，
 * 卡片 / 账单 / 贷款 / 投资 / 汇率状态算一遍就够，拆成两个入口只是让用户
 * 「同一件事要去两个地方看」。现在一个标题栏 + 一个切换，数据不重复推导。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlanningScreen(
    onNavigateBack: () -> Unit,
    onNavigate: (PlanningTarget) -> Unit,
    initialTab: PlanningTab = PlanningTab.TODO,
    viewModel: PlanningViewModel = hiltViewModel()
) {
    var tab by rememberSaveable { mutableStateOf(initialTab) }
    val summary by viewModel.todoSummary.collectAsStateWithLifecycle()
    val calendarEntries by viewModel.calendarEntries.collectAsStateWithLifecycle()

    val subtitle = if (tab == PlanningTab.TODO) summary.headline
    else if (calendarEntries.isEmpty()) "该区间暂无资金事项"
    else "${calendarEntries.size} 项资金事项"

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("财务日程", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        Text(
                            subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (summary.overdue > 0) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            SingleChoiceSegmentedButtonRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp)
            ) {
                PlanningTab.entries.forEachIndexed { index, item ->
                    SegmentedButton(
                        selected = tab == item,
                        onClick = { tab = item },
                        shape = SegmentedButtonDefaults.itemShape(index, PlanningTab.entries.size)
                    ) { Text(item.label) }
                }
            }
            // 两个视图复用同一个 ViewModel：切过去时数据不用重算，也不会出现
            // 「待办说没事、日历说逾期」这种自己打自己的情况。
            when (tab) {
                PlanningTab.TODO -> TodoContent(
                    onNavigate = onNavigate,
                    viewModel = viewModel,
                    modifier = Modifier.weight(1f)
                )
                PlanningTab.CALENDAR -> CalendarContent(
                    onNavigate = onNavigate,
                    viewModel = viewModel,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}
