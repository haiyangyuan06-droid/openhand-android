package org.openhand.evidence;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.graphics.Rect;
import android.os.Bundle;
import android.util.Base64;
import android.util.Xml;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import org.xmlpull.v1.XmlSerializer;

/** Disposable test-only inspector. It has no Activity and never suppresses target accessibility services. */
public final class NonSuppressingDump extends Instrumentation {
    private static final int MAX_NODES = 600;
    private int count = 0;
    @Override public void onCreate(Bundle args) { super.onCreate(args); start(); }
    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            UiAutomation ui = getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
            if (ui == null) throw new IllegalStateException("Non-suppressing UiAutomation unavailable");
            AccessibilityServiceInfo info = ui.getServiceInfo();
            info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            ui.setServiceInfo(info);
            try { ui.waitForIdle(200, 4000); } catch (java.util.concurrent.TimeoutException ignored) {}
            AccessibilityNodeInfo root = ui.getRootInActiveWindow();
            if (root == null) throw new IllegalStateException("Active root unavailable");
            StringWriter sw = new StringWriter();
            XmlSerializer x = Xml.newSerializer();
            x.setOutput(sw);
            x.startDocument("UTF-8", true);
            x.startTag(null,"hierarchy");
            node(x,root,0);
            // Add only actual OpenHand HUD overlay windows, not unrelated background apps.
            for (AccessibilityWindowInfo window : ui.getWindows()) {
                if (window.getId() == root.getWindowId()) continue;
                AccessibilityNodeInfo overlay = window.getRoot();
                if (overlay != null && "com.openhand.agent".contentEquals(overlay.getPackageName()==null?"":overlay.getPackageName())
                      && hasHud(overlay,0)) node(x,overlay,0);
            }
            x.endTag(null,"hierarchy");
            x.endDocument();
            byte[] bytes = sw.toString().getBytes(StandardCharsets.UTF_8);
            if (bytes.length>350000) throw new IllegalStateException("Inspection XML exceeds bound");
            result.putString("xml_b64",Base64.encodeToString(bytes,Base64.NO_WRAP));
            result.putString("mode","FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES");
            finish(Activity.RESULT_OK,result);
        } catch(Throwable e) {
            result.putString("error",e.getClass().getSimpleName()+": "+String.valueOf(e.getMessage()));
            finish(Activity.RESULT_CANCELED,result);
        }
    }
    private boolean hasHud(AccessibilityNodeInfo n,int depth) {
        if (depth>12) return false;
        String id=n.getViewIdResourceName();
        if (id!=null && id.startsWith("com.openhand.agent:id/hud_")) return true;
        for(int i=0;i<n.getChildCount();i++){
            AccessibilityNodeInfo child=n.getChild(i);
            if(child!=null&&hasHud(child,depth+1)) return true;
        }
        return false;
    }
    private void node(XmlSerializer x, AccessibilityNodeInfo n, int depth) throws java.io.IOException {
        if (++count>MAX_NODES || depth>45) throw new IllegalStateException("Inspection node bound reached");
        Rect b=new Rect();n.getBoundsInScreen(b);
        x.startTag(null,"node");
        a(x,"text",n.getText());a(x,"content-desc",n.getContentDescription());a(x,"resource-id",n.getViewIdResourceName());
        a(x,"class",n.getClassName());a(x,"package",n.getPackageName());
        a(x,"clickable",Boolean.toString(n.isClickable()));a(x,"checkable",Boolean.toString(n.isCheckable()));
        a(x,"checked",Boolean.toString(n.isChecked()));a(x,"enabled",Boolean.toString(n.isEnabled()));
        a(x,"focused",Boolean.toString(n.isFocused()));a(x,"scrollable",Boolean.toString(n.isScrollable()));
        a(x,"bounds","["+b.left+","+b.top+"]["+b.right+","+b.bottom+"]");
        for(int i=0;i<n.getChildCount();i++){
            AccessibilityNodeInfo child=n.getChild(i);
            if(child!=null&&child.isVisibleToUser())node(x,child,depth+1);
        }
        x.endTag(null,"node");
    }
    private static void a(XmlSerializer x,String key,CharSequence value) throws java.io.IOException {
        StringBuilder out=new StringBuilder();
        if(value!=null)for(int i=0;i<value.length();) {
            int cp=Character.codePointAt(value,i);i+=Character.charCount(cp);
            if(cp==9||cp==10||cp==13||(cp>=32&&cp<=0xd7ff)||(cp>=0xe000&&cp<=0xfffd)||(cp>=0x10000&&cp<=0x10ffff))out.appendCodePoint(cp);
        }
        x.attribute(null,key,out.toString());
    }
}
