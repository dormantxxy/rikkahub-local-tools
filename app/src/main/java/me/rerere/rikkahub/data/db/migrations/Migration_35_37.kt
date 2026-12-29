package me.rerere.rikkahub.data.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

private fun SupportSQLiteDatabase.hasColumn(table: String, column: String): Boolean =
    query("PRAGMA table_info(`$table`)").use { cursor ->
        val nameIndex = cursor.getColumnIndex("name")
        var found = false
        while (cursor.moveToNext()) {
            if (cursor.getString(nameIndex) == column) {
                found = true
                break
            }
        }
        found
    }

/**
 * 会话表新增专家 / 专家团两列。
 *
 * 35 → 37 用于从没有专家的旧版本直接升上来；36 → 37 用于已经装过只带 expert_ids 的测试版。
 * 两列都带默认值 '[]'，逐列检查是否存在，重复执行也不会报错。
 */
val Migration_35_37 = object : Migration(35, 37) {
    override fun migrate(db: SupportSQLiteDatabase) {
        if (!db.hasColumn("ConversationEntity", "expert_ids")) {
            db.execSQL("ALTER TABLE `ConversationEntity` ADD COLUMN `expert_ids` TEXT NOT NULL DEFAULT '[]'")
        }
        if (!db.hasColumn("ConversationEntity", "expert_team_ids")) {
            db.execSQL("ALTER TABLE `ConversationEntity` ADD COLUMN `expert_team_ids` TEXT NOT NULL DEFAULT '[]'")
        }
    }
}

val Migration_36_37 = object : Migration(36, 37) {
    override fun migrate(db: SupportSQLiteDatabase) {
        if (!db.hasColumn("ConversationEntity", "expert_team_ids")) {
            db.execSQL("ALTER TABLE `ConversationEntity` ADD COLUMN `expert_team_ids` TEXT NOT NULL DEFAULT '[]'")
        }
    }
}

/** 会话表新增单专家模式列：只召唤一位专家时可直接跟专家聊（true）或交给主模型派发（false） */
val Migration_37_38 = object : Migration(37, 38) {
    override fun migrate(db: SupportSQLiteDatabase) {
        if (!db.hasColumn("ConversationEntity", "expert_direct")) {
            db.execSQL("ALTER TABLE `ConversationEntity` ADD COLUMN `expert_direct` INTEGER NOT NULL DEFAULT 0")
        }
    }
}

/** 会话表新增「AI 生成专家」开关列：开启后才把专家创建工具暴露给模型 */
val Migration_38_39 = object : Migration(38, 39) {
    override fun migrate(db: SupportSQLiteDatabase) {
        if (!db.hasColumn("ConversationEntity", "expert_creator")) {
            db.execSQL("ALTER TABLE `ConversationEntity` ADD COLUMN `expert_creator` INTEGER NOT NULL DEFAULT 0")
        }
    }
}

/** 新增专家运行记录表：保存每次专家运行的思考/工具调用过程，供界面回看（不进模型上下文） */
val Migration_39_40 = object : Migration(39, 40) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `expert_runs` (
                `id` TEXT NOT NULL,
                `conversationId` TEXT NOT NULL,
                `expertId` TEXT NOT NULL,
                `expertName` TEXT NOT NULL,
                `expertIcon` TEXT NOT NULL,
                `modelName` TEXT NOT NULL,
                `status` TEXT NOT NULL,
                `stepsJson` TEXT NOT NULL,
                `error` TEXT NOT NULL,
                `createdAt` INTEGER NOT NULL,
                `finishedAt` INTEGER,
                PRIMARY KEY(`id`)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_expert_runs_conversationId` ON `expert_runs` (`conversationId`)")
    }
}
