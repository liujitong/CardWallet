package xyz.mlxkj.cradwallet

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import xyz.mlxkj.cradwallet.data.DefaultBanks
import xyz.mlxkj.cradwallet.data.DefaultLogos
import xyz.mlxkj.cradwallet.data.repository.BankRepository
import xyz.mlxkj.cradwallet.data.repository.LogoRepository
import xyz.mlxkj.cradwallet.ui.component.ReleaseNotesText
import xyz.mlxkj.cradwallet.ui.component.releaseNotesFor
import xyz.mlxkj.cradwallet.ui.component.VISIBLE_RELEASE_COUNT
import xyz.mlxkj.cradwallet.ui.navigation.AppNavGraph
import xyz.mlxkj.cradwallet.ui.navigation.BottomNavBar
import xyz.mlxkj.cradwallet.ui.navigation.bottomNavItems
import xyz.mlxkj.cradwallet.ui.theme.CradWalletTheme
import xyz.mlxkj.cradwallet.util.AppVersion
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var logoRepository: LogoRepository

    @Inject
    lateinit var bankRepository: BankRepository

    @Inject
    lateinit var database: xyz.mlxkj.cradwallet.data.database.AppDatabase

    /**
     * 通知等外部入口要求打开的页面（路由字符串）。
     *
     * 用 StateFlow 而不是 `remember { mutableStateOf(...) }`：通知在应用**已经在运行**时
     * 走的是 `onNewIntent`，这时组合函数早已执行过一次，只有状态流才能把新意图送进 UI。
     */
    private val pendingRoute = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingRoute.value = intent?.getStringExtra(EXTRA_NAV_ROUTE)
        enableEdgeToEdge()
        setContent {
            xyz.mlxkj.cradwallet.ui.component.DatabaseStartup(database) { pendingChanges ->
                CradWalletTheme {
                    val navController = rememberNavController()
                    val navBackStackEntry by navController.currentBackStackEntryAsState()
                    val currentRoute = navBackStackEntry?.destination?.route
                    val scope = rememberCoroutineScope()

                    // 通知点进来时直接落到对应页面（例如「信用卡账单」），而不是只打开首页。
                    val requestedRoute by pendingRoute.collectAsStateWithLifecycle()
                    LaunchedEffect(requestedRoute) {
                        requestedRoute?.let { route ->
                            navController.navigate(route) { launchSingleTop = true }
                            pendingRoute.value = null
                        }
                    }

                    // 在子页面（卡片详情、添加/编辑）隐藏底部导航栏
                    val showBottomBar = currentRoute in bottomNavItems.map { it.route }

                    // Logo 迁移弹窗状态
                    var showLogoMigrationDialog by remember { mutableStateOf(false) }
                    var outdatedLogoOrgs by remember { mutableStateOf<List<String>>(emptyList()) }

                    // 银行数据迁移弹窗状态
                    var showBankMigrationDialog by remember { mutableStateOf(false) }
                    var outdatedBankNames by remember { mutableStateOf<List<String>>(emptyList()) }

                    // 更新日志弹窗状态
                    var showChangelogDialog by remember { mutableStateOf(pendingChanges) }

                    // 启动时检查迁移
                    LaunchedEffect(Unit) {
                        val prefs = getSharedPreferences("card_wallet_prefs", Context.MODE_PRIVATE)
                        val storedLogoVersion = prefs.getInt("logo_data_version", 0)

                        // 检查 Logo 是否需要更新
                        if (storedLogoVersion < DefaultLogos.LOGO_DATA_VERSION) {
                            val outdated = findOutdatedLogos()
                            if (outdated.isNotEmpty()) {
                                outdatedLogoOrgs = outdated
                                showLogoMigrationDialog = true
                            } else {
                                // 没有过期的 Logo，直接更新版本号
                                prefs.edit().putInt("logo_data_version", DefaultLogos.LOGO_DATA_VERSION).apply()
                            }
                        }

                        // 检查银行数据是否需要更新
                        val storedBankVersion = prefs.getInt("bank_data_version", 0)
                        if (storedBankVersion < DefaultBanks.BANK_DATA_VERSION) {
                            // 平安旧默认标识属于应用自带数据修复，静默替换；否则全新安装也会
                            // 因默认 SVG 内含历史标记而每次看到“需要更新”的误报。
                            updateDefaultPabLogoIfNeeded()
                            val outdatedBanks = findOutdatedBanks()
                            if (outdatedBanks.isNotEmpty()) {
                                outdatedBankNames = outdatedBanks
                                showBankMigrationDialog = true
                            } else {
                                prefs.edit().putInt("bank_data_version", DefaultBanks.BANK_DATA_VERSION).apply()
                            }
                        }
                        // 卡等级默认数据版本登记：默认等级由数据库迁移 8→9 / 建库种子写入，
                        // 属于技术性预置数据，无需弹窗确认；此处仅记录版本号，
                        // 供未来默认等级列表更新时（递增 CARD_LEVEL_DATA_VERSION）判断是否需要同步。
                        val storedLevelVersion = prefs.getInt("card_level_data_version", 0)
                        if (storedLevelVersion < xyz.mlxkj.cradwallet.data.DefaultCardLevels.CARD_LEVEL_DATA_VERSION) {
                            prefs.edit()
                                .putInt("card_level_data_version", xyz.mlxkj.cradwallet.data.DefaultCardLevels.CARD_LEVEL_DATA_VERSION)
                                .apply()
                        }


                    }

                    // Logo 迁移弹窗
                    if (showLogoMigrationDialog && !showChangelogDialog) {
                        AlertDialog(
                            onDismissRequest = { showLogoMigrationDialog = false },
                            title = { Text("更新卡组织标识") },
                            text = {
                                Column {
                                    Text("以下卡组织的标识已更新，是否同步到本地？")
                                    Spacer(modifier = Modifier.height(8.dp))
                                    outdatedLogoOrgs.forEach { org ->
                                        Text("• $org")
                                    }
                                }
                            },
                            confirmButton = {
                                TextButton(onClick = {
                                    scope.launch {
                                        updateLogos()
                                        val prefs = getSharedPreferences("card_wallet_prefs", Context.MODE_PRIVATE)
                                        prefs.edit().putInt("logo_data_version", DefaultLogos.LOGO_DATA_VERSION).apply()
                                        showLogoMigrationDialog = false
                                    }
                                }) {
                                    Text("确认更新")
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = {
                                    // 用户拒绝更新，也更新版本号避免下次再提示
                                    val prefs = getSharedPreferences("card_wallet_prefs", Context.MODE_PRIVATE)
                                    prefs.edit().putInt("logo_data_version", DefaultLogos.LOGO_DATA_VERSION).apply()
                                    showLogoMigrationDialog = false
                                }) {
                                    Text("暂不更新")
                                }
                            }
                        )
                    }

                    // 银行数据迁移弹窗
                    if (showBankMigrationDialog && !showChangelogDialog && !showLogoMigrationDialog) {
                        AlertDialog(
                            onDismissRequest = { showBankMigrationDialog = false },
                            title = { Text("更新银行数据") },
                            text = {
                                Column {
                                    Text("以下银行的数据已更新，是否同步到本地？")
                                    Spacer(modifier = Modifier.height(8.dp))
                                    outdatedBankNames.forEach { name ->
                                        Text("• $name")
                                    }
                                }
                            },
                            confirmButton = {
                                TextButton(onClick = {
                                    scope.launch {
                                        updateBanks()
                                        val prefs = getSharedPreferences("card_wallet_prefs", Context.MODE_PRIVATE)
                                        prefs.edit().putInt("bank_data_version", DefaultBanks.BANK_DATA_VERSION).apply()
                                        showBankMigrationDialog = false
                                    }
                                }) {
                                    Text("确认更新")
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = {
                                    val prefs = getSharedPreferences("card_wallet_prefs", Context.MODE_PRIVATE)
                                    prefs.edit().putInt("bank_data_version", DefaultBanks.BANK_DATA_VERSION).apply()
                                    showBankMigrationDialog = false
                                }) {
                                    Text("暂不更新")
                                }
                            }
                        )
                    }

                    // 首启只展示当前安装版本；完整历史由「关于 → 更新日志」承载。
                    if (showChangelogDialog) {
                        val currentVersion = AppVersion.displayName(this@MainActivity)
                        // 只显示当前安装版本的日志：跨版本升级也不连弹多个弹窗。
                        val shownNotes = releaseNotesFor(currentVersion)
                        AlertDialog(
                            onDismissRequest = { },
                            // 标题跟随安装包版本，不写死版本号
                            title = { Text("更新日志 ${AppVersion.displayName(this@MainActivity)}") },
                            text = {
                                Column(
                                    modifier = Modifier.verticalScroll(rememberScrollState())
                                ) {
                                    ReleaseNotesText(shownNotes)
                                }
                            },
                            confirmButton = {
                                TextButton(onClick = {
                                    val prefs = getSharedPreferences("card_wallet_prefs", 0)
                                    if (prefs.edit().putBoolean("changelog_pending", false)
                                        .putLong("changelog_read_version_code", packageManager.getPackageInfo(packageName, 0).longVersionCode).commit()) showChangelogDialog = false
                                }) {
                                    Text("知道了")
                                }
                            }
                        )
                    }

                    Scaffold(
                        bottomBar = {
                            if (showBottomBar) {
                                BottomNavBar(navController = navController)
                            }
                        }
                    ) { innerPadding ->
                        AppNavGraph(
                            navController = navController,
                            // 外层 Scaffold 已经把「状态栏 / 导航栏」高度作为 innerPadding 下发给内容，
                            // 而子页面自己的 TopAppBar（默认 windowInsets = 系统栏顶部）和嵌套 Scaffold
                            // 会再加一次同样的高度，表现为顶部出现约两倍状态栏高的空白。
                            // 这里把这份 innerPadding 标记为「已消费」，子页面读到的系统栏 insets 归零，
                            // 系统栏间距只由外层 Scaffold 提供一次。
                            modifier = Modifier
                                .padding(innerPadding)
                                .consumeWindowInsets(innerPadding)
                        )
                    }
                }
            }
        }
    }

    /**
     * 查找过期的 Logo（数据库中 SVG 与默认值不一致的）
     */
    private suspend fun findOutdatedLogos(): List<String> {
        val outdated = mutableListOf<String>()
        val defaults = DefaultLogos.all()

        for (default in defaults) {
            val dbLogo = logoRepository.getLogoByOrganizationOnce(default.organization)
            if (dbLogo != null) {
                // 比较 SVG 数据（去除空白字符后比较）
                if (dbLogo.svgData.trim() != default.svgData.trim()) {
                    outdated.add(default.displayName)
                }
            }
        }

        return outdated
    }

    /**
     * 更新所有默认 Logo 到数据库
     */
    private suspend fun updateLogos() {
        val defaults = DefaultLogos.all()
        for (default in defaults) {
            logoRepository.upsert(default)
        }
    }

    /**
     * 查找需要同步的银行：**库里缺的那几家**，加上仍是旧默认值的标识。
     *
     * 以前这里逐个写死 `if (code == "CDB")`，于是每加一家银行都要改两处
     * （查询 + 写入），漏一处就变成「全新安装能看到、老用户永远看不到」——
     * 而老用户根本不知道自己缺了什么。现在按 [DefaultBanks] 整表比对：
     * 缺行就报「新增」，有行但标识是空的就报「缺标识」。
     *
     * 两件事都不做：不覆盖用户自己改过的标识，不按名字猜银行（只认 `code`）。
     */
    private suspend fun findOutdatedBanks(): List<String> {
        val outdated = mutableListOf<String>()
        for (bank in DefaultBanks.all()) {
            val existing = bankRepository.getBankByCodeOnce(bank.code)
            when {
                existing == null -> outdated.add("${bank.displayName}（新增）")
                existing.horizontalLogoSvg.isBlank() && bank.horizontalLogoSvg.isNotBlank() ->
                    outdated.add("${bank.displayName}（缺标识）")
            }
        }
        val icbc = bankRepository.getBankByCodeOnce("ICBC")
        val icbcTarget = assets.open("icbc_horizontal.svg").bufferedReader().use { it.readText() }
        if (icbc != null &&
            isDefaultIcbcHorizontal(icbc.horizontalLogoSvg) &&
            normalizeSvg(icbc.horizontalLogoSvg) != normalizeSvg(icbcTarget)
        ) {
            outdated.add("中国工商银行（横版标识）")
        }
        return outdated
    }

    /**
     * 判断工行横板 Logo 是否仍是应用写入过的默认值。
     *
     * 覆盖两种历史默认值：
     * - `0 0 1024 1024`：画布留有大量空白，横向图形被等比压小（本次要修正的问题）
     * - `0 0 1600 530`：更早的内置默认值
     *
     * 用户自定义的 Logo 一律返回 false，避免升级时用默认值覆盖用户的选择。
     */
    private fun isDefaultIcbcHorizontal(svg: String): Boolean {
        if (svg.isBlank()) return true // 尚未写入过默认值
        return svg.contains("0 0 1024 1024") || svg.contains("0 0 1600 530")
    }

    /**
     * 把默认银行数据同步进库：先补齐缺的（含只在 assets 里有横版标识的那几家），
     * 再把仍是旧默认值的标识换掉。
     *
     * 顺序不能反：补齐用的必须是**带 assets 的完整默认值**，否则国开行会被写成
     * 「有记录、横版标识是空串」，而空串又会被下一次比对判成「缺标识」，
     * 于是每次启动都弹一次同样的窗口。
     */
    private suspend fun updateBanks() {
        val icbcHorizontal = runCatching {
            assets.open("icbc_horizontal.svg").bufferedReader().use { it.readText() }
        }.getOrDefault("")
        val cdbHorizontal = runCatching {
            assets.open("cdb_horizontal.svg").bufferedReader().use { it.readText() }
        }.getOrDefault("")
        val cdbSmall = runCatching {
            assets.open("cdb_small.svg").bufferedReader().use { it.readText() }
        }.getOrDefault("")

        // ① 补齐默认数据里有、库里没有的银行；已存在但标识为空的，只填空不覆盖。
        DefaultBanks.all(icbcHorizontal, cdbHorizontal, cdbSmall).forEach { bank ->
            val existing = bankRepository.getBankByCodeOnce(bank.code)
            when {
                existing == null -> bankRepository.upsert(bank)
                existing.horizontalLogoSvg.isBlank() && bank.horizontalLogoSvg.isNotBlank() ->
                    bankRepository.upsert(
                        existing.copy(
                            horizontalLogoSvg = bank.horizontalLogoSvg,
                            smallLogoSvg = existing.smallLogoSvg.ifBlank { bank.smallLogoSvg },
                        )
                    )
            }
        }

        // ② 换掉仍是旧默认值的标识（用户改过的保持原样）。
        val icbc = bankRepository.getBankByCodeOnce("ICBC")
        if (icbc != null && icbcHorizontal.isNotBlank() && isDefaultIcbcHorizontal(icbc.horizontalLogoSvg)) {
            bankRepository.upsert(icbc.copy(horizontalLogoSvg = icbcHorizontal))
        }
        val pab = bankRepository.getBankByCodeOnce("PAB")
        if (pab != null && pab.horizontalLogoSvg.contains("PClogo_银行")) {
            runCatching {
                assets.open("pab_horizontal.svg").use { it.bufferedReader().readText() }
            }.getOrNull()?.let { bankRepository.upsert(pab.copy(horizontalLogoSvg = it)) }
        }
    }

    /** 只替换应用历史默认值，不覆盖用户自定义的平安银行标识。 */
    private suspend fun updateDefaultPabLogoIfNeeded() {
        val pab = bankRepository.getBankByCodeOnce("PAB") ?: return
        if (!pab.horizontalLogoSvg.contains("PClogo_银行")) return
        val target = assets.open("pab_horizontal.svg").bufferedReader().use { it.readText() }
        if (normalizeSvg(pab.horizontalLogoSvg) != normalizeSvg(target)) {
            bankRepository.upsert(pab.copy(horizontalLogoSvg = target))
        }
    }

    private fun normalizeSvg(svg: String): String = svg.replace(Regex("\\s+"), "")

    /** 应用已在运行时，通知再次点击走这里（配合 CLEAR_TOP + SINGLE_TOP 复用实例）。 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra(EXTRA_NAV_ROUTE)?.let { pendingRoute.value = it }
    }

    companion object {
        /**
         * 外部入口（账单 / 还款提醒通知）指定要打开的页面路由，
         * 取值见 [xyz.mlxkj.cradwallet.ui.navigation.NavRoute]。
         */
        const val EXTRA_NAV_ROUTE = "xyz.mlxkj.cradwallet.NAV_ROUTE"
    }
}
