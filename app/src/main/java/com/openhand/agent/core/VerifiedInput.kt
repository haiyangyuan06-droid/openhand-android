package com.openhand.agent.core

/** Device adapter must obtain evidence from the current root and the actual input focus, never a stale cached node. */
data class InputTargetEvidence(
    val packageName: String,
    val windowId: Int?,
    val element: UiElement,
    val focused: Boolean,
    val visible: Boolean,
    val enabled: Boolean
)

object VerifiedInput {
    fun matches(expectedPackage: String, expectedWindow: Int?, expected: UiElement,
                actual: InputTargetEvidence, requireFocus: Boolean, expectedText: String? = null): Boolean {
        val node = actual.element
        if (expectedPackage.isBlank() || expectedWindow == null ||
            actual.packageName != expectedPackage || actual.windowId != expectedWindow ||
            !actual.visible || !actual.enabled || !expected.editable || expected.isPassword ||
            !node.editable || node.isPassword || (requireFocus && !actual.focused)) return false
        if (expected.className.isBlank() || expected.className != node.className ||
            !expected.bounds.isValid || expected.bounds != node.bounds) return false
        val strong = when {
            expected.nativeUniqueId.isNotBlank() -> expected.nativeUniqueId == node.nativeUniqueId
            expected.resourceId.isNotBlank() -> expected.resourceId == node.resourceId
            expected.hintText.isNotBlank() || expected.contentDesc.isNotBlank() ->
                expected.hintText == node.hintText && expected.contentDesc == node.contentDesc
            else -> false
        }
        if (!strong || expected.resourceId != node.resourceId ||
            expected.contentDesc != node.contentDesc || expected.hintText != node.hintText) return false
        if (expectedText != null && node.text != expectedText) return false
        return SafetyGuard.classifyNodeSignals(node.text,node.contentDesc,node.hintText,node.resourceId,node.className,true,node.isPassword).isEmpty()
    }

    /** Dependencies are invoked in order. Every failure is terminal; never re-target another field. */
    suspend fun <T> execute(
        text: String, submit: Boolean,
        focusTarget: suspend () -> Boolean,
        beforeWrite: suspend () -> T?,
        write: (T, String) -> Boolean,
        afterWrite: suspend () -> T?,
        beforeSubmit: suspend () -> T?,
        enter: (T) -> Boolean
    ): ExecutionResult {
        fun failed(message: String) = ExecutionResult(false, message, ExecutionOutcome.INPUT_FAILED)
        fun partial(message: String) = ExecutionResult(false, message, ExecutionOutcome.INPUT_SUBMIT_FAILED)
        if (!focusTarget()) return failed("目标输入框未能确认聚焦，已暂停，未写入")
        val target = beforeWrite() ?: return failed("写入前输入焦点、窗口、控件或安全状态无法确认，已暂停，未写入")
        if (!write(target, text)) return failed("目标输入框拒绝写入，已暂停，请人工核对")
        if (afterWrite() == null) return partial("写入动作已被接受，但结果无法核实，已暂停，未自动提交")
        if (!submit) return ExecutionResult(true,"已核验目标输入框的写入结果",ExecutionOutcome.INPUT_WRITTEN)
        val submitTarget = beforeSubmit() ?: return partial("已输入，但提交前焦点、窗口、控件或内容发生变化；未提交")
        if (!enter(submitTarget)) return partial("已输入，但系统拒绝提交动作；请人工核对，未确认提交")
        return ExecutionResult(true,"已输入，系统已接受提交动作（业务结果仍需核实）",ExecutionOutcome.INPUT_SUBMIT_ACCEPTED)
    }
}
