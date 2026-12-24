package burpshot;

import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.StringSelection;
import java.awt.datatransfer.Transferable;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.io.File;
import java.nio.file.Path;
import java.util.List;

final class Clipboards {

    private Clipboards() {
    }

    /** Offers both the pixels and the saved file, so image editors and chat apps can each take what they support. */
    static boolean copyImage(Image image, Path file) {
        return set(new ImageSelection(image, file.toFile()));
    }

    static boolean copyText(String text) {
        return set(new StringSelection(text));
    }

    private static boolean set(Transferable t) {
        try {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(t, null);
            return true;
        } catch (IllegalStateException | HeadlessException e) {
            return false;
        }
    }

    private record ImageSelection(Image image, File file) implements Transferable {

        @Override
        public DataFlavor[] getTransferDataFlavors() {
            return new DataFlavor[]{DataFlavor.imageFlavor, DataFlavor.javaFileListFlavor};
        }

        @Override
        public boolean isDataFlavorSupported(DataFlavor flavor) {
            return DataFlavor.imageFlavor.equals(flavor) || DataFlavor.javaFileListFlavor.equals(flavor);
        }

        @Override
        public Object getTransferData(DataFlavor flavor) throws UnsupportedFlavorException {
            if (DataFlavor.imageFlavor.equals(flavor)) {
                return image;
            }
            if (DataFlavor.javaFileListFlavor.equals(flavor)) {
                return List.of(file);
            }
            throw new UnsupportedFlavorException(flavor);
        }
    }
}
