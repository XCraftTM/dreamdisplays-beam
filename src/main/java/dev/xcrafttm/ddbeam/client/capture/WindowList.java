package dev.xcrafttm.ddbeam.client.capture;

import com.sun.jna.Function;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import com.sun.jna.win32.StdCallLibrary;
import dev.xcrafttm.ddbeam.DdBeam;

import java.util.ArrayList;
import java.util.List;

/**
 * The application windows on Windows (what a taskbar shows: visible, titled, not owned, no tool windows, not
 * cloaked), through user32 with JNA.
 */
public final class WindowList {
    private interface EnumProc extends StdCallLibrary.StdCallCallback {
        boolean invoke(Pointer hwnd, Pointer param);
    }

    private WindowList() {
    }

    public static synchronized List<CaptureSource> list() {
        if (!Sources.os().equals("windows")) return List.of();
        List<CaptureSource> out = new ArrayList<>();
        Memory value = new Memory(4);
        Memory pid = new Memory(4);
        Memory[] textBuf = {new Memory(512)};
        try {
            NativeLibrary user32 = NativeLibrary.getInstance("user32");
            Function isVisible = user32.getFunction("IsWindowVisible", Function.ALT_CONVENTION);
            Function textLength = user32.getFunction("GetWindowTextLengthW", Function.ALT_CONVENTION);
            Function text = user32.getFunction("GetWindowTextW", Function.ALT_CONVENTION);
            Function getWindow = user32.getFunction("GetWindow", Function.ALT_CONVENTION);
            Function exStyle = user32.getFunction(Native.POINTER_SIZE == 8 ? "GetWindowLongPtrW" : "GetWindowLongW", Function.ALT_CONVENTION);
            Function processId = user32.getFunction("GetWindowThreadProcessId", Function.ALT_CONVENTION);
            Function cloaked;
            try {
                cloaked = NativeLibrary.getInstance("dwmapi").getFunction("DwmGetWindowAttribute", Function.ALT_CONVENTION);
            } catch (UnsatisfiedLinkError e) {
                cloaked = null;
            }
            Function dwm = cloaked;
            EnumProc visit = (hwnd, param) -> {
                try {
                    if (isVisible.invokeInt(new Object[]{hwnd}) == 0) return true;
                    if (getWindow.invokePointer(new Object[]{hwnd, 4 /* GW_OWNER */}) != null) return true;
                    long style = Native.POINTER_SIZE == 8
                            ? exStyle.invokeLong(new Object[]{hwnd, -20 /* GWL_EXSTYLE */})
                            : exStyle.invokeInt(new Object[]{hwnd, -20 /* GWL_EXSTYLE */});
                    if ((style & 0x80 /* WS_EX_TOOLWINDOW */) != 0) return true;
                    if (dwm != null) {
                        value.setInt(0, 0);
                        if (dwm.invokeInt(new Object[]{hwnd, 14 /* DWMWA_CLOAKED */, value, 4}) == 0 && value.getInt(0) != 0) return true;
                    }
                    int length = textLength.invokeInt(new Object[]{hwnd});
                    if (length <= 0) return true;
                    long needed = (length + 1) * 2L;
                    if (textBuf[0].size() < needed) {
                        closeQuietly(textBuf[0]);
                        textBuf[0] = new Memory(needed);
                    }
                    textBuf[0].setShort((long) length * 2L, (short) 0);
                    text.invokeInt(new Object[]{hwnd, textBuf[0], length + 1});
                    String rawTitle = textBuf[0].getWideString(0);
                    String displayTitle = rawTitle.trim();
                    if (displayTitle.isEmpty() || displayTitle.equals("Program Manager")) return true;
                    pid.setInt(0, 0);
                    processId.invokeInt(new Object[]{hwnd, pid});
                    // keep untrimmed rawTitle in name (for exact gdigrab title= matching), trimmed displayTitle in title
                    out.add(new CaptureSource(CaptureSource.Kind.WINDOW, pid.getInt(0), rawTitle, 0, 0, 0, 0,
                            displayTitle, Pointer.nativeValue(hwnd)));
                } catch (RuntimeException ignored) {
                }
                return true;
            };
            user32.getFunction("EnumWindows", Function.ALT_CONVENTION).invokeInt(new Object[]{visit, null});
        } catch (RuntimeException | UnsatisfiedLinkError e) {
            DdBeam.LOGGER.warn("Could not list the windows: {}", e.toString());
        } finally {
            closeQuietly(value);
            closeQuietly(pid);
            closeQuietly(textBuf[0]);
        }
        return out;
    }

    private static void closeQuietly(Object mem) {
        if (mem instanceof AutoCloseable c) {
            try {
                c.close();
            } catch (Exception ignored) {
            }
        }
    }
}
