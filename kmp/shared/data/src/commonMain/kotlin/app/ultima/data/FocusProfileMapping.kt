package app.ultima.data

import app.ultima.domain.*
import app.ultima.protocol.FocusProfile

internal fun FocusProfile.localPolicy(revision: Long = 0) =
    FocusPolicy(
            revision = revision,
            enabled = false,
            match = FocusMatch.valueOf(match),
            tasksEnabled = tasksEnabled,
            timeEnabled = timeEnabled,
            taskIds = taskIds.toSet(),
            appIds = appIds.toSet(),
            releaseTime = releaseTime,
            zoneId = zoneId,
            overrideDay = null,
        )
        .validated()

internal fun FocusPolicy.profile(account: LinkedAccount) =
    FocusProfile(
        account.deviceId,
        account.accountId,
        account.deviceId,
        account.deviceName,
        match.name,
        tasksEnabled,
        timeEnabled,
        taskIds.sorted(),
        appIds.sorted(),
        releaseTime,
        zoneId,
    )
