# room-impl（手写 Room 生成代码副本）

手动流水线 build_manual.py 不跑 KSP，编译时优先用
`app/build/generated/ksp/debug/kotlin/com/yueying/player/data/db/` 下的
*_Impl.kt；该目录缺失时回退用本目录副本，避免 `gradle clean`/删 build
后手动包编不过。两处逐文件哈希必须一致，且实体/impl 一致性
（表/索引期望集/identity hash/版本/迁移链）由 build_manual.py
room_impl_sources 门禁校验，不一致默认失败。

- 当前 schema：AppDatabase v5 八表（history/favorites/search_history/
  sources/sync_cursors/deleted_items/local_items/cache_meta）+ 6 个
  二级索引（实体 @Index 声明）+ 非实体 FTS5 虚拟表 local_items_fts
  （Room 2.6.1 无 @Fts5，手写建表/同步，无 fts5 模块降 FTS4→LIKE，
  见 AppDatabase.kt 头注）。identity/legacy hash 均为
  `a71d6c85f4b837f944c66f7d8aa047b1`，即 Room 编译器
  legacyIdentityHash 算法值（表 CREATE 按表名排序 + 索引 legacy 串
  按实体声明序 + 视图串，以 "?\_(?)_/?" 拼接 MD5；v5 纠正，
  此前手写口径与编译器不一致，见 AppDatabase.kt 头注）。
- 改实体时：同步改 AppDatabase.kt（实体+Migration+version）、generated
  与本目录两处 *_Impl（含 onValidateSchema 索引期望集），并按上
  算法重算 hash。
- 将来跑 Gradle/KSP：编译器会重生成 generated 下 impl（identity hash
  变为编译器新算法值，legacy hash 与上一致，设备旧库可通过校验不
  清数据）；但生成代码不含 FTS 手写建表/清理，LocalSearchStore
  已做缺表补建自愈。届时本目录副本仅作回退，不参与 Gradle 编译
  （不在 src 下）。
