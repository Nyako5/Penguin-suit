package dev.penguinsuit.media;

import dev.penguinsuit.config.BridgeConfig;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import javax.imageio.*;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.MemoryCacheImageInputStream;

/** Keep the sender's input budget separate from the size the recipient can accept. */
public final class IncomingMedia {
    private static final String STREAM = "javax_imageio_gif_stream_1.0";
    private static final String FRAME = "javax_imageio_gif_image_1.0";
    public record Prepared(byte[] bytes, MediaInspector.Info info) {}

    public static Prepared prepare(byte[] input, BridgeConfig cfg, boolean gifsAllowed, int gifDimension,
                                   long uploadLimit) throws IOException {
        if (input.length > cfg.maxDownloadBytes) throw new MediaException("file_too_large", input.length, cfg.maxDownloadBytes);
        long limit = Math.min(cfg.maxForwardBytes, Math.min(cfg.maxDownloadBytes, uploadLimit));
        if (limit < 1) throw new MediaException("invalid_upload_limit");
        boolean gif = GifMode.isGif(input);
        boolean still = gif && "STATIC".equals(cfg.media.incomingGifMode);
        if (gif && "TEXT".equals(cfg.media.incomingGifMode)) throw new MediaException("gif_text_mode");
        if (gif && !still && !gifsAllowed) throw new MediaException("gif_disabled");
        int edge = gif && !still ? Math.min(gifDimension, cfg.maxDimension) : cfg.maxDimension;
        if (edge < 1) throw new MediaException("invalid_gif_dimension");
        if (gif && input.length < 13) throw new MediaException("invalid_image");
        byte[] data = input;
        // An edge limit is an output constraint. The pixel/frame budgets still apply to the source.
        for (int attempt = 0; attempt < 3; attempt++) {
            if (Thread.currentThread().isInterrupted()) throw new MediaException("cancelled");
            try {
                data = fit(input, cfg, gif, still, edge, limit, attempt);
                break;
            } catch (MediaException e) {
                if (attempt == 2 || !"encoded_image_too_large".equals(e.getMessage())) throw e;
            }
        }
        var info = new MediaInspector().inspect(data, cfg, gifsAllowed, gifDimension);
        return new Prepared(data, info);
    }

    private static byte[] fit(byte[] bytes, BridgeConfig cfg, boolean gif, boolean still, int edge, long limit, int attempt) throws IOException {
        try (var in = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) throw new MediaException("unsupported_format");
            var reader = readers.next();
            try {
                String format = reader.getFormatName();
                if (gif ? !format.equalsIgnoreCase("gif") : !format.equalsIgnoreCase("png") && !format.equalsIgnoreCase("jpeg"))
                    throw new MediaException("unsupported_format");
                reader.setInput(in, false, !gif);
                int w = gif ? u16(bytes, 6) : reader.getWidth(0), h = gif ? u16(bytes, 8) : reader.getHeight(0);
                MediaInspector.checkDimensions(w, h, 16384, cfg.maxPixels);
                if (!still && Math.max(w, h) <= edge && bytes.length <= limit) return bytes;
                int frames = gif ? MediaInspector.frameCount(reader, cfg, w, h) : 1;
                var writers = ImageIO.getImageWritersByFormatName(still ? "png" : format);
                if (!writers.hasNext()) throw new MediaException("image_encoder_missing");
                var writer = writers.next();
                try (var out = new LimitedImageOutput(limit, "encoded_image_too_large")) {
                    writer.setOutput(out);
                    if (gif && !still) {
                        double scale = Math.min(1.0, (double)edge / Math.max(w,h));
                        if (bytes.length > limit) scale = Math.min(scale, Math.sqrt(0.75 * limit / bytes.length));
                        if (scale <= 0) throw new MediaException("invalid_gif_dimension");
                        writeGif(reader, writer, w, h, frames, scale * Math.pow(0.65, attempt));
                    } else {
                        // Subsample while decoding, avoiding a full-size second buffer. Preserve PNG alpha.
                        var param = reader.getDefaultReadParam();
                        int step = Math.ceilDiv(Math.max(w, h), edge);
                        if (bytes.length > limit) step = Math.max(step, Math.max(2, (int)Math.ceil(Math.sqrt((double)w * h * 5 / limit))));
                        step = Math.min(Math.max(w, h), step << attempt);
                        param.setSourceSubsampling(step, step, 0, 0);
                        var image = reader.read(0, param);
                        try { writer.write(image); } finally { image.flush(); }
                    }
                    return out.bytes();
                } catch (IIOException e) {
                    for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause())
                        if (cause instanceof MediaException media) throw media;
                    throw e;
                } finally { writer.dispose(); }
            } finally { reader.dispose(); }
        }
    }

    // Reuse the source palette and disposal instructions rather than quantizing each frame.
    // Map partial frame boundaries in canvas coordinates so patches stay aligned when scaled.
    private static void writeGif(ImageReader reader, ImageWriter writer, int w, int h, int frames, double scale) throws IOException {
        int width = Math.max(1, (int)Math.round(w * scale)), height = Math.max(1, (int)Math.round(h * scale));
        var stream = writer.getDefaultStreamMetadata(null);
        var root = (IIOMetadataNode)reader.getStreamMetadata().getAsTree(STREAM);
        var screen = node(root, "LogicalScreenDescriptor");
        screen.setAttribute("logicalScreenWidth", Integer.toString(width));
        screen.setAttribute("logicalScreenHeight", Integer.toString(height));
        stream.setFromTree(STREAM, root);
        writer.prepareWriteSequence(stream);
        for (int i = 0; i < frames; i++) {
            if (Thread.currentThread().isInterrupted()) throw new MediaException("cancelled");
            var tree = (IIOMetadataNode)reader.getImageMetadata(i).getAsTree(FRAME);
            var desc = node(tree, "ImageDescriptor");
            int left = Integer.parseInt(desc.getAttribute("imageLeftPosition"));
            int top = Integer.parseInt(desc.getAttribute("imageTopPosition"));
            int fw = reader.getWidth(i), fh = reader.getHeight(i);
            if (left < 0 || top < 0 || left + fw > w || top + fh > h) throw new MediaException("invalid_frame_bounds");
            int x = Math.min(width - 1, boundary(left, w, width));
            int y = Math.min(height - 1, boundary(top, h, height));
            int tw = Math.max(1, boundary(left + fw, w, width) - x);
            int th = Math.max(1, boundary(top + fh, h, height) - y);
            var frame = reader.read(i);
            try {
                var palette = frame.getColorModel();
                var raster = palette.createCompatibleWritableRaster(tw, th);
                var scaled = new BufferedImage(palette, raster, false, null);
                try {
                    var source = frame.getRaster();
                    int[] columns = new int[tw];
                    for (int col = 0; col < tw; col++) columns[col] = sample(x + col, width, w, left, fw);
                    for (int row = 0; row < th; row++) {
                        int sy = sample(y + row, height, h, top, fh);
                        for (int col = 0; col < tw; col++) raster.setSample(col, row, 0, source.getSample(columns[col], sy, 0));
                    }
                    desc.setAttribute("imageLeftPosition", Integer.toString(x));
                    desc.setAttribute("imageTopPosition", Integer.toString(y));
                    desc.setAttribute("imageWidth", Integer.toString(tw));
                    desc.setAttribute("imageHeight", Integer.toString(th));
                    desc.setAttribute("interlaceFlag", "FALSE");
                    var meta = writer.getDefaultImageMetadata(ImageTypeSpecifier.createFromRenderedImage(scaled), null);
                    meta.setFromTree(FRAME, tree);
                    writer.writeToSequence(new IIOImage(scaled, null, meta), null);
                } finally { scaled.flush(); }
            } finally { frame.flush(); }
        }
        writer.endWriteSequence();
    }
    private static int boundary(int pos, int source, int target) {
        return (int)Math.ceil((double)pos * target / source - 0.5);
    }
    private static int sample(int pos, int target, int source, int offset, int length) {
        return Math.clamp((int)((pos + 0.5) * source / target) - offset, 0, length - 1);
    }
    private static IIOMetadataNode node(IIOMetadataNode root, String name) throws MediaException {
        var child = (IIOMetadataNode)root.getElementsByTagName(name).item(0);
        if (child == null) throw new MediaException("invalid_gif_metadata");
        return child;
    }
    private static int u16(byte[] b, int i) { return (b[i] & 255) | ((b[i+1] & 255) << 8); }
    private IncomingMedia() {}
}
