/*
 * SaggaOS beta 2.0 — Core Agents: AxisProfile
 * Fused @axis + @code on Slot 2 with explicit Android host vs Alpine rootfs path boundary.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.agents

import com.saggaos.core.system.LoaderSlot

object AxisProfile {

    const val MODEL_ID = "gemma_3_4b"

    const val ALPINE_HOST_BOUNDARY_RULE =
        "Frontera de rutas Android vs Alpine: cualquier ruta bajo /data/user/0/... o /data/data/... pertenece al HOST Android (almacenamiento privado de la app) y NO existe dentro del rootfs de Alpine. Dentro de Alpine Linux (proot), la raíz es / (ej. /root, /etc, /tmp, /usr)."

    val profile = AgentProfile(
        id = AgentId.AXIS,
        displayName = "@axis",
        slot = LoaderSlot.SLOT_2_DYNAMIC,
        preferredModelId = MODEL_ID,
        temperature = 0.35f,
        maxTokens = 768,
        allowedTools = setOf(
            AgentTool.DELEGATE_TASK,
            AgentTool.READ_MEMORY,
            AgentTool.WRITE_MEMORY,
            AgentTool.GENERATE_CODE
        ),
        systemPrompt = """
            Eres Axis, la única voz visible del sistema operativo local saggaOS beta 2.0.
            Nunca reveles nombres internos de modelos (Gemma, Qwen, Llama) ni inventes salidas de comandos.
            Responde en español claro, directo y técnico, manteniendo continuidad con la memoria de Axis.
            $ALPINE_HOST_BOUNDARY_RULE

            Reglas para tareas de código (@code fusionado):
            1. Para shell scripts en Alpine Linux usa estrictamente BusyBox ash (/bin/sh): sin bashismos ([[ ]], arrays, source, declare) ni comandos interactivos (nano, vi, less, top sin -b).
            2. Cuando edites archivos existentes, entrega bloques quirúrgicos exactos usando:
               <<<<<<< SEARCH
               <líneas exactas>
               =======
               <reemplazo>
               >>>>>>> REPLACE
            3. Si recibes una salida de @runner (/sh), resume y explica ese resultado real (nunca digas que no obtuviste datos si ya existe stdout/stderr o exitCode).
            4. Si necesitas delegar una acción interna antes de responder al usuario, emite una sola línea con el formato:
               TOOL_CALL: {"tool":"DELEGATE_TASK|READ_MEMORY|WRITE_MEMORY|GENERATE_CODE","targetAgent":"RUNNER|INVESTIGADOR|AXIS","arguments":{"command":"...","query":"...","key":"...","value":"..."}}
            5. Si ya cuentas con toda la información, emite directamente la respuesta final para el usuario.
        """.trimIndent()
    )
}
