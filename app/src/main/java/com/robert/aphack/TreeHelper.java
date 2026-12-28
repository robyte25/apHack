package com.robert.aphack;

import com.robert.aphack.models.FolderNode;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class TreeHelper {

    public static FolderNode buildTree(List<JSONObject> folders, String rootId) {
        Map<String, FolderNode> nodes = new HashMap<>();
        FolderNode root = new FolderNode(rootId, "");
        root.path.put("", rootId);
        nodes.put(rootId, root);

        for (JSONObject item : folders) {
            String id = item.optString("id");
            String name = item.optString("name", "");
            if (!id.isEmpty()) {
                nodes.putIfAbsent(id, new FolderNode(id, name));
            }
        }

        for (JSONObject item : folders) {
            String id = item.optString("id");
            FolderNode node = nodes.get(id);
            if (node == null) continue;

            JSONArray parents = item.optJSONArray("parents");
            String parentId = (parents != null && parents.length() > 0) ? parents.optString(0, null) : null;
            FolderNode parent = (parentId != null) ? nodes.get(parentId) : root;
            if (parent == null) parent = root;

            parent.children.add(node);
            node.path.clear();
            node.path.putAll(parent.path);
            node.path.put(parent.name, parent.id);
            node.path.put(node.name, node.id);
        }
        return root;
    }

    public static FolderNode findPath(FolderNode current, String target) {
        if (current == null) return null;
        if ("".equals(target)) return current;

        String currentPath = "".equals(current.name)
                ? ""
                : String.join("/", current.path.keySet()).replaceAll("^/+", "");
        if (target.equals(currentPath)) {
            return current;
        }
        for (FolderNode child : current.children) {
            FolderNode found = findPath(child, target);
            if (found != null) return found;
        }
        return null;
    }

    public static String md5Hex(File file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            try (FileInputStream fis = new FileInputStream(file)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = fis.read(buffer)) != -1) {
                    digest.update(buffer, 0, read);
                }
            }
            byte[] hash = digest.digest();
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IOException("MD5 calculation failed", e);
        }
    }

    public static Map<String, String> buildCookieMap(String cookieHeader) {
        Map<String, String> map = new LinkedHashMap<>();
        if (cookieHeader == null || cookieHeader.isBlank()) return map;
        for (String part : cookieHeader.split(";")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length == 2) {
                map.put(kv[0].trim(), kv[1].trim());
            }
        }
        return map;
    }

    private TreeHelper() {}
}
