package com.robert.aphack.models;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class FolderNode {
    public final String id;
    public final String name;
    public final List<FolderNode> children = new ArrayList<>();
    public final Map<String, String> path = new LinkedHashMap<>();

    public FolderNode(String id, String name) {
        this.id = id;
        this.name = name;
    }
}
