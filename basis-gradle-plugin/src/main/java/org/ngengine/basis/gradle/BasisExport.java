package org.ngengine.basis.gradle;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.apache.tools.ant.types.selectors.SelectorUtils;
import org.gradle.api.GradleException;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Builds texture variants in a staging copy. Source files are never removed:
 * the caller receives an exclusion set for its own copy operation.
 */
final class BasisExport {
    private static final int HEADER = 80;
    private static final int ENTRY = 24;
    private static final byte[] KTX2 = {(byte) 0xab, 75, 84, 88, 32, 50, 48, (byte) 0xbb, 13, 10, 26, 10};

    private BasisExport() {}

    static Set<String> prepare(EncodeBasisTexturesTask task, Path staging, int maximum,
            Map<String, Integer> limits, boolean omitOriginals, List<String> keep, boolean tiledBasisOnly)
            throws IOException, InterruptedException {
        if ((maximum != 0 && maximum < 4) || limits.values().stream().anyMatch(n -> n != 0 && n < 4)) {
            throw new GradleException("Texture limits must be 0 or at least 4");
        }
        Path root = staging.toRealPath();
        for (String directory : task.getResourceDirectories().get()) {
            Path source = task.getProject().file(directory).toPath();
            if (Files.isDirectory(source) && root.startsWith(source.toRealPath())) {
                throw new GradleException("Texture staging must be outside application resources: " + root);
            }
        }

        List<Path> encoded = new ArrayList<>();
        Map<Path, Integer> requiredLayers = new HashMap<>();
        try (Stream<Path> files = Files.walk(root)) {
            files.filter(Files::isRegularFile).forEach(path -> {
                if (path.toString().endsWith(".basis")) {
                    encoded.add(path);
                } else if (omitOriginals && TiledAtlasScanner.isTiledDescriptor(path)) {
                    NodeList images = TiledAtlasScanner.readDescriptor(path).getElementsByTagName("image");
                    for (int i = 0; i < images.getLength(); i++) {
                        Element image = (Element) images.item(i);
                        String name = image.getAttribute("source");
                        if (name.isBlank() || name.contains(":")) {
                            continue;
                        }
                        Element parent = (Element) image.getParentNode();
                        int count = 0;
                        if ("tileset".equals(parent.getTagName()) && image.hasAttribute("width")
                                && image.hasAttribute("height") && parent.hasAttribute("tilecount")
                                && Integer.parseInt(image.getAttribute("width")) > 0
                                && Integer.parseInt(image.getAttribute("height")) > 0) {
                            count = Integer.parseInt(parent.getAttribute("tilecount"));
                            NodeList tiles = parent.getElementsByTagName("tile");
                            for (int j = 0; j < tiles.getLength(); j++) {
                                Element tile = (Element) tiles.item(j);
                                count = Math.max(count, Integer.parseInt(tile.getAttribute("id")) + 1);
                            }
                        }
                        requiredLayers.merge(path.resolveSibling(name).normalize(), count,
                                (a, b) -> a <= 0 || b <= 0 ? 0 : Math.max(a, b));
                    }
                }
            });
        }

        Set<String> omitted = new HashSet<>();
        Map<Path, TiledAtlas> atlases = null;
        Path encoder = null;
        for (Path file : encoded) {
            String name = file.getFileName().toString();
            Path original = file.resolveSibling(name.substring(0, name.length() - ".basis".length()));
            String relative = root.relativize(original).toString().replace('\\', '/');
            int limit = maximum;
            for (Map.Entry<String, Integer> rule : limits.entrySet()) {
                if (SelectorUtils.matchPath(rule.getKey(), relative, true)) {
                    limit = rule.getValue();
                    break;
                }
            }
            if (Files.isSymbolicLink(file) || (limit == 0 && !omitOriginals)) {
                continue;
            }

            // Ignore legacy Basis streams and malformed sidecars without hiding their originals.
            byte[] data = Files.readAllBytes(file);
            if (data.length < HEADER || !Arrays.equals(data, 0, KTX2.length, KTX2, 0, KTX2.length)) {
                continue;
            }
            ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
            int width = b.getInt(20), height = b.getInt(24), layers = b.getInt(32), levels = b.getInt(40);
            if (width <= 0 || height <= 0 || layers < 0 || b.getInt(28) != 0 || b.getInt(36) != 1
                    || levels <= 0 || levels > 32 || data.length < HEADER + levels * ENTRY) {
                continue;
            }
            boolean valid = true;
            for (int i = HEADER; i < HEADER + levels * ENTRY; i += ENTRY) {
                long start = b.getLong(i), size = b.getLong(i + 8);
                if (start < HEADER + levels * ENTRY || size <= 0 || size > data.length - start) {
                    valid = false;
                    break;
                }
            }
            if (!valid) {
                continue;
            }

            if (limit > 0 && Math.max(width, height) > limit) {
                int skip = 0;
                while (Math.max(width, height) > limit) {
                    width = Math.max(1, width >> 1);
                    height = Math.max(1, height >> 1);
                    skip++;
                }
                if (((width | height) & 3) == 0 && levels > skip && b.getInt(44) == 2
                        && b.getLong(72) == 0 && b.getInt(48) == HEADER + ENTRY * levels) {
                    promoteMip(file, b, skip, width, height, levels);
                } else {
                    if (!Files.isRegularFile(original)) {
                        throw new GradleException("Missing original image for resampling: " + relative);
                    }
                    if (encoder == null) {
                        encoder = task.resolveBasisuExecutable();
                    }
                    int cap = limit & ~3;
                    width = Math.max(4, Math.min(cap, (width + 2) & ~3));
                    height = Math.max(4, Math.min(cap, (height + 2) & ~3));

                    if (layers > 0) {
                        if (atlases == null) {
                            atlases = new HashMap<>();
                            for (TiledAtlas atlas : TiledAtlasScanner.scan(List.of(root))) {
                                atlases.put(atlas.getImagePath(), atlas);
                            }
                        }
                        TiledAtlas atlas = atlases.get(original);
                        if (atlas == null || atlas.getTileCount() != layers) {
                            throw new GradleException("Missing matching atlas layout for " + relative);
                        }
                        task.encodeAtlas(encoder, file, atlas, width, height);
                    } else {
                        List<String> command = new ArrayList<>();
                        command.add(encoder.toString());
                        command.addAll(task.getBasisuArguments().get());
                        command.addAll(List.of("-resample", String.valueOf(width), String.valueOf(height),
                                "-output_file", file.toString(), original.toString()));
                        task.runEncoder(command, file);
                    }
                }
            }

            Integer required = requiredLayers.get(original);
            if (!omitOriginals || !Files.isRegularFile(original)
                    || keep.stream().anyMatch(pattern -> SelectorUtils.matchPath(pattern, relative, true))
                    || (required != null && !tiledBasisOnly)
                    || (layers > 0 && (required == null || required <= 0 || required > layers))) {
                continue;
            }
            omitted.add(relative);
        }
        return omitted;
    }

    /**
     * Promote an existing Zstd mip without decoding it. KTX2 stores its
     * independent frames from smallest to largest, after the index and metadata.
     */
    private static void promoteMip(Path file, ByteBuffer b, int skip, int width, int height, int levels)
            throws IOException {
        int removed = skip * ENTRY;
        int first = HEADER + removed;
        long end = b.getLong(first) + b.getLong(first + 8);
        if (end > b.getLong(first - ENTRY)) {
            throw new GradleException("Invalid KTX2 mip layout in " + file);
        }
        b.putInt(20, width);
        b.putInt(24, height);
        b.putInt(40, levels - skip);
        b.putInt(48, b.getInt(48) - removed);
        if (b.getInt(56) != 0) {
            b.putInt(56, b.getInt(56) - removed);
        }
        for (int i = first; i < HEADER + levels * ENTRY; i += ENTRY) {
            b.putLong(i, b.getLong(i) - removed);
        }
        try (OutputStream stream = Files.newOutputStream(file)) {
            stream.write(b.array(), 0, HEADER);
            stream.write(b.array(), first, (int) end - first);
        }
    }
}
