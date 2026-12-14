# 数据结构

- 库文件：两端都是 `card_wallet2.db`（手机上在应用私有目录，电脑上在程序目录）。
- `user_version`：**3**。Room identity hash：`ee416268651f5aa8a917775aaf9277af`。
- 权威建表脚本：`pc/cardwallet_pc/sql/schema_v3.sql`。
  Android 由 Room 实体生成同名同构的库，`tools/check_schema_parity.py` 逐表逐列、
  逐索引逐外键核对两端；不一致就是构建级错误，不允许发布。

## 三条硬规则

1. **金额只有一个家**：当前金额只存在于 `account_positions`
   （主键 `(账户, 类型, 币种)`）。贷款 / 投资 / 账单上的金额是**语义不同**的另一回事
   （合同条款、已发生业务），不与当前头寸相加。
2. **金额一律是 INTEGER 最小货币单位**：CNY/USD/EUR = 2 位，JPY/KRW/VND/IDR/LAK/CLP = 0 位，
   KWD/BHD/JOD/OMR/TND = 3 位，其余按 2 位。**`NULL` = 未知，绝不等于 0**。
3. **卡片归属只有一个真相**：`cards.accountId`。没有第二张「当前归属」表。

## 表清单（20 张）

| 表 | 作用 |
|---|---|
| `banks` | 机构（银行）资料、标识、统一账户模式 |
| `card_organization_logos` | 卡组织标识 |
| `card_organization_levels` | 卡组织等级 |
| `cards` | 卡片 = 一份合同（年费、生命周期、归属） |
| `card_faces` | 卡面（卡号、卡种名、卡组织、图像） |
| `financial_accounts` | **账务主体**：账单日、还款日、本位币、机构、类型 |
| `account_positions` | **金额的唯一来源** |
| `credit_card_statements` | 账单：主体是账户，`subjectType` 标明是账户级还是按卡 |
| `statement_payments` | 还款流水（含负额冲正） |
| `loans` | 贷款**条款** |
| `investments` | 投资**条款** |
| `bank_credit_limits` | 银行 × 币种授信额度 |
| `bank_credit_limit_archive` | 额度变更归档 |
| `bank_reward_points` | 积分 |
| `financial_events` | 自定义财务事项 |
| `repayment_fx_profiles` | 外币还款档案 |
| `bank_fx_quotes` | 银行牌价 / 成交价 |
| `fx_purchase_records` | 购汇记录 |
| `fx_purchase_allocations` | 购汇核销 |
| `fx_alert_rules` | 汇率提醒规则 |

> 汇率**不落库**：实时牌价与成交价只走 `bank_fx_quotes`，估值用「当日汇率」，
> 不缓存历史汇率表——留着一张三天前的汇率，等于让人把它当成今天的用。

## 字段级约定

| 约定 | 说明 |
|---|---|
| **金额列一律 `*Minor`（INTEGER）** | 最小货币单位。读写都走 `Amount`（Kotlin）/ `money.py`（Python），别处不许自己乘除 100 |
| **语义拆分** | `loans.originalPrincipalMinor`（合同本金）≠ `LOAN_PRINCIPAL` 头寸（剩余未还）；`investments.costMinor`（投入成本）≠ `INVESTMENT_VALUE` 头寸（当前估值）。净资产只按头寸算一次，估值优先 |
| **账单主体显式化** | `credit_card_statements.subjectType`（`ACCOUNT` / `CARD`）+ `accountId`（NOT NULL）；`cardId` 只是「出账卡留痕」且可空。卡注销 / 换绑不改写历史账单 |
| **没有 `uuid` / `revision`** | 不做跨端增量同步，所以不需要版本戳；两端读的是同一份全量备份 |
| **迁移链只有 1 → 2 → 3** | 更早的库由 `DatabaseBackup` 校验后交给 Room 升级；超出范围直接拒绝并提示，不做静默转换 |

## 两端如何保持一致

```
Android Room 实体 --KSP--> app/schemas/.../3.json
                                   |
                    tools/check_schema_parity.py
                                   |
pc/cardwallet_pc/sql/schema_v3.sql --+
```

脚本比对：列（名 / 亲和类型 / 非空 / 默认值）、主键、索引、外键。
`sqlite_sequence` / `android_metadata` / `room_master_table` / `sqlite_stat1` 属于内部表，跳过。

Android 侧还有 `IdentityHashGuardTest`：导入闸门与启动预检共用的
`DatabaseCompatibility.IDENTITY_HASHES`（版本 → 哈希）必须与**每一份** KSP 导出的
`<version>.json` 逐字相等——手抄迟早对不上，而对不上的后果是「导入成功、重启即崩」。
PC 侧同一张表在 `migrations.py`，由 `pc/tests/test_identity_hash.py` 三方钉死。

## 改结构时怎么改

```bash
# 1. 改实体 → 构建一次，让 KSP 导出新的 <version>.json
# 2. 用导出文件重新生成三样东西（**不要手写 DDL**）：
python tools/gen_room_baseline.py --write
#    → pc/cardwallet_pc/sql/schema_vN.sql        建库脚本
#    → android/.../database/RoomBaseline.kt      迁移用的规范 DDL
#    → pc/cardwallet_pc/sql/v{N-1}_to_vN.sql     变更脚本
# 3. 两端一致性与守卫：
python tools/check_schema_parity.py
python tools/gen_room_baseline.py --diff <某个真实库>
```

**为什么必须生成、不许手写**：Room 打开库时会逐表比对 `TableInfo`（列名、可空性、
默认值、索引、外键），任何一张表不符就整库迁移失败——用户看到的是「无法完成数据升级」，
旧库还在、应用却打不开。手写 DDL 与 Room 期望漂移过一次，`RoomBaselineTest` 与
`pc/tests/test_schema_v3_alignment.py` 就是那次事故留下的守卫。

顺带记住两个「看起来等价、实际不等价」的点：

- `DEFAULT NULL` 与「没有默认值」在 Room 眼里**不是一回事**；
- 整表重建迁移必须自己备份 / 恢复 `sqlite_sequence`，否则删过的 id 会被重新发放，
  别处指向它的引用会凭空复活。
