# 非法物品清理與累加式安全封禁 (v0.4.2-dev)

## 處罰

非法物品製造 (ILLEGAL_ITEM_CREATION) 與製作卡服機 (LAG_MACHINE_CREATION)
採同一規則：每件獨立確認的事件累加 24 小時封禁並踢出，計算方式
max(目前時間, 未到期封禁時間) + 24h。若已到期則重新計算一天。
相同來源及事件 UUID 的重送不重複處罰，即使管理員已解除封禁亦然。
其他經確認惡意攻擊的既有永久封鎖保持不變；聊天每週積分歸零與安全封禁獨立。
原 SQLite 自動建立獨立限時封禁表，不覆寫既有永久封鎖。
必須一起更新所有後端及 Velocity，舊版不會讀取新增的限時封禁。

## 啟用前

預設不清理、不自動處罰。僅在確認規則的生存世界啟用。
Purpur: config.yml 的 items.enabled=true 並填寫 items.worlds（確切世界名稱）。
Fabric/Forge: chatguard-native.properties 的 items.enabled=true 適用該後端全部維度，
不要在不受限制的創造服啟用。items.auto-ban-creation=false 可先停用自動封禁，
但已啟用的清理仍會移除物品，因此請先在備份測試世界檢查。
實際清理會移除整疊違規物品，紀錄原因及持有者（若已知），不保存完整物品還原備份。

檢查註冊的附魔最大等級（含附魔書）、實際堆疊上限及明確禁止的物品 ID。
例如原版鋒利 V 合法、鋒利 255 不合法。禁止清單可依伺服器調整；items.exempt-ids
是整項物品的明確例外，會跳過全部檢查。Mod、資料包、特殊活動物品及歷史物品可能
與原版規則不同。本功能不是完整的生存可取得性判定器，尚未完整涵蓋
任意自訂 NBT/components、互斥附魔、巢狀容器、離線玩家檔案、未開啟容器、
模組專用儲存等。

Purpur 掃描線上玩家背包、終界箱、開啟的實體容器，並攔截創造物品提交、
掉落物生成、玩家及漏斗撿取。Native 掃描線上背包及終界箱，攔截創造物品提交、
掉落物生成、玩家撿取；尚未涵蓋所有世界容器。
撿取、持有或發現非法物品不等於製造證據。直接提交尚未持有的非法創造物品
視為違規製造嘗試，在接受前攔截；既有相似物品及短期清理後的重送不自動封禁。
chatguard.items.exempt（Purpur，預設 OP）與 Native 已設定管理員免自動封禁，
但受限制世界仍清理非法物品。每玩家在處罰寫入期間防止重複追加。
寫入失敗則不宣稱已封禁。

## 其他可信證據

Purpur 本機 console:
  cgsecurity confirm-item UUID SOURCE EVENT_UUID EVIDENCE
  cgsecurity confirm-lag-machine UUID SOURCE EVENT_UUID EVIDENCE
Fabric/Forge 已設定管理員:
  /cg confirm-item UUID SOURCE EVENT_UUID EVIDENCE
  /cg confirm-lag-machine UUID SOURCE EVENT_UUID EVIDENCE
Velocity 本機 console（啟用共享資料庫及 security.accept-trusted-evidence）:
  cgnet confirm-item UUID SOURCE EVENT_UUID EVIDENCE
  cgnet confirm-lag-machine UUID SOURCE EVENT_UUID EVIDENCE

來源及 UUID 必須為獨立確認事件的穩定識別。重試請沿用同一 ID。
勿使用既有 generic confirm-attack / confirm 指令處罰這兩類（原有指令仍為永久封鎖）。
卡服機作者尚無通用自動歸因；TPS 下降、玩家靠近區塊、持有非法物品均不能證明製造。
可信偵測器或管理員確認的事件使用相同的 24h 規則；區塊隔離/回滾機制獨立。
既有 unban 會解除該玩家的限時及永久封鎖。

更新公告及遊戲條款須與共享政策版本協調；此版未靜默覆寫既有條款。
CI 使用合成物品資料與兩個 SQLite 連線；仍須實機驗證各版本事件/Mixin、
實際 Modpack 相容性、清理範圍及切服封禁，才能正式啟用。
