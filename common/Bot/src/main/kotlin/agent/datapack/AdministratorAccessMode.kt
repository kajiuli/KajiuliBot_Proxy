package agent.datapack

import agent.provider.AdminMode

/** 机器人管理员的判定方式。 */
enum class AdministratorAccessMode {
    QQ,
    MANUAL,
    BOTH;

    companion object {
        fun fromConfig(mode: AdminMode): AdministratorAccessMode = when (mode) {
            AdminMode.QQ -> QQ
            AdminMode.CONFIG, AdminMode.OWNER -> MANUAL
            AdminMode.BOTH -> BOTH
        }
    }
}