package maestro.orchestra.yaml

import com.fasterxml.jackson.annotation.JsonCreator

/**
 * YAML shape for the `reboot` command: reboot the device, then wait until the app is resumed.
 *
 *   - reboot
 *   - reboot: com.example.app
 *   - reboot:
 *       appId: com.example.app
 *       timeout: 300000
 *       label: "Reboot the box"
 *
 * `appId` defaults to the flow's own appId. `timeout` (milliseconds) covers the restart, the app resuming and
 * the driver reconnect.
 */
data class YamlReboot(
    val appId: String? = null,
    val timeout: Long? = null,
    val label: String? = null,
    val optional: Boolean = false,
) {

    companion object {

        @JvmStatic
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        fun parse(appId: String) = YamlReboot(
            appId = appId,
        )

    }

}
