package com.openhand.agent.core

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class VerifiedInputTest {
    private val target = UiElement(2,text="before", resourceId="org.example.notes:id/title",className="EditText",
        bounds=Bounds(10,20,250,80),editable=true,hintText="Search",nativeUniqueId="stable")
    private val evidence = InputTargetEvidence("org.example.notes",7,target,true,true,true)
    private fun accepted(e:InputTargetEvidence, expectedText:String="before") =
        VerifiedInput.matches("org.example.notes",7,target,e,true,expectedText)

    @Test fun finalEvidenceRejectsFocusLossUnknownWindowAppChangeAndDifferentTarget() {
        assertTrue(accepted(evidence))
        assertFalse(accepted(evidence.copy(focused=false)))
        assertFalse(accepted(evidence.copy(windowId=null)))
        assertFalse(accepted(evidence.copy(windowId=8)))
        assertFalse(accepted(evidence.copy(packageName="")))
        assertFalse(accepted(evidence.copy(packageName="org.example.other")))
        assertFalse(accepted(evidence.copy(element=target.copy(nativeUniqueId="different"))))
        assertFalse(accepted(evidence.copy(element=target.copy(resourceId="org.example.notes:id/other"))))
        assertFalse(accepted(evidence.copy(element=target.copy(bounds=Bounds(10,21,250,80)))))
        assertFalse(accepted(evidence.copy(element=target.copy(isPassword=true))))
        assertFalse(accepted(evidence.copy(element=target.copy(hintText="请输入密码"))))
        assertFalse(accepted(evidence.copy(element=target.copy(editable=false))))
        assertFalse(accepted(evidence.copy(element=target.copy(text="unexpected"))))
        assertFalse(accepted(evidence.copy(visible=false)))
        assertFalse(accepted(evidence.copy(enabled=false)))
    }
    @Test fun focusRefusalPreventsAllWrites()=runTest {
        val r=VerifiedInput.execute<String>("new",true,{false},{error("must not read")},{_,_->error("must not write")},{error("must not read")},{error("must not submit")},{error("must not enter")})
        assertEquals(ExecutionOutcome.INPUT_FAILED,r.outcome);assertFalse(r.success)
    }
    @Test fun prewriteRefusalPreventsAllWrites()=runTest {
        val r=VerifiedInput.execute<String>("new",true,{true},{null},{_,_->error("must not write")},{error("must not read")},{error("must not submit")},{error("must not enter")})
        assertEquals(ExecutionOutcome.INPUT_FAILED,r.outcome);assertFalse(r.success)
    }
    @Test fun refusedSetTextNeverSubmits()=runTest {
        val r=VerifiedInput.execute("new",true,{true},{"node"},{_,_->false},{error("must not read")},{error("must not submit")},{error("must not enter")})
        assertEquals(ExecutionOutcome.INPUT_FAILED,r.outcome);assertFalse(r.success)
    }
    @Test fun changedPostWriteTargetNeverSubmits()=runTest {
        val r=VerifiedInput.execute("new",true,{true},{"node"},{_,_->true},{null},{error("must not submit")},{error("must not enter")})
        assertEquals(ExecutionOutcome.INPUT_SUBMIT_FAILED,r.outcome);assertFalse(r.success)
    }
    @Test fun independentSubmitCheckRefusesChangedFocus()=runTest {
        val r=VerifiedInput.execute("new",true,{true},{"node"},{_,_->true},{"node"},{null},{error("must not enter")})
        assertEquals(ExecutionOutcome.INPUT_SUBMIT_FAILED,r.outcome);assertFalse(r.success)
    }
    @Test fun enterRefusalIsNotSubmissionSuccess()=runTest {
        val r=VerifiedInput.execute("new",true,{true},{"node"},{_,_->true},{"node"},{"node"},{false})
        assertEquals(ExecutionOutcome.INPUT_SUBMIT_FAILED,r.outcome);assertFalse(r.success)
    }
    @Test fun distinctWriteOnlyAndAcceptedEnterOutcomes()=runTest {
        val write=VerifiedInput.execute("new",false,{true},{"node"},{_,_->true},{"node"},{error("must not submit")},{error("must not enter")})
        assertEquals(ExecutionOutcome.INPUT_WRITTEN,write.outcome);assertTrue(write.success)
        val submit=VerifiedInput.execute("new",true,{true},{"node"},{_,_->true},{"node"},{"node"},{true})
        assertEquals(ExecutionOutcome.INPUT_SUBMIT_ACCEPTED,submit.outcome);assertTrue(submit.success)
    }
}
