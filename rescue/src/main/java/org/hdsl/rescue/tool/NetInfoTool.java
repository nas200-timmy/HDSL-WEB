/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.hdsl.rescue.core.AgentAccess;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/// Pure-Java port-in-use check and process lookup via JDK ProcessHandle — never shells out to lsof/ss/netstat/ps.
@NotNullByDefault
public final class NetInfoTool implements Tool {

    @Override
    public String name() {
        return "NetInfo";
    }

    @Override
    public String description() {
        return "Check whether TCP ports are in use (free/busy) and find processes by name or port by pure Java "
                + "(JDK ProcessHandle + direct socket bind test, no external commands). "
                + "PREFERENCE ORDER: on a full shell with lsof/ss/netstat installed, Bash `lsof -i`/`ss -ltnp` can show "
                + "the exact owning PID for non-Java sockets and is fine to use. Use THIS tool FIRST when lsof/ss/netstat "
                + "are missing (busybox minimal / minimal Debian/Alpine), on Windows without parsing netstat, or whenever "
                + "you just need a fast reliable free/busy port check and a list of running Java/node/python processes. "
                + "Note: socket bind tests the local listener state; mapping a non-Java process's exact listening port to PID "
                + "without OS tools has platform limits, so port_owner_pid is reported only when /proc/net/tcp + inode lookup succeeds.";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("ports", ToolSupport.prop("string", "Comma-separated ports to test, e.g. 3080,37241,8080 (1-65535)"));
        props.add("processFilter", ToolSupport.prop("string", "Optional substring to match process commandLine/command (case-insensitive), e.g. java, node, studio"));
        props.add("maxProcesses", ToolSupport.prop("integer", "Max process entries to return (default 30, max 100)"));
        return ToolSupport.objectSchema(props);
    }

    @Override
    public boolean mutates() {
        return false;
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws Exception {
        JsonObject out = new JsonObject();
        String portsRaw = ToolSupport.str(args, "ports");
        if (portsRaw != null && !portsRaw.isBlank()) {
            JsonArray ports = new JsonArray();
            for (String s : portsRaw.split(",")) {
                String t = s.trim();
                if (t.isEmpty()) continue;
                int port;
                try {
                    port = Integer.parseInt(t);
                } catch (NumberFormatException e) {
                    throw new ToolException("非法端口号: " + t);
                }
                if (port < 1 || port > 65535) throw new ToolException("端口超出范围 1-65535: " + port);
                JsonObject row = new JsonObject();
                row.addProperty("port", port);
                String probeResult = probePort(port);
                row.addProperty("status", probeResult);
                Long ownerPid = findLinuxPortOwner(port);
                if (ownerPid != null) row.addProperty("ownerPid", ownerPid);
                ports.add(row);
            }
            out.add("ports", ports);
        }

        String filter = ToolSupport.str(args, "processFilter");
        int max = Math.max(1, Math.min(100, ToolSupport.intOr(args, "maxProcesses", 30)));
        if ((filter != null && !filter.isBlank()) || portsRaw == null || portsRaw.isBlank()) {
            JsonArray procs = new JsonArray();
            String f = filter == null ? null : filter.toLowerCase(Locale.ROOT).trim();
            List<ProcessHandle> handles = new ArrayList<>();
            ProcessHandle.allProcesses().forEach(handles::add);
            handles.sort((a, b) -> Long.compare(b.pid(), a.pid()));
            for (ProcessHandle ph : handles) {
                ProcessHandle.Info info = ph.info();
                String cmd = info.command().orElse("");
                String full = info.commandLine().orElse(cmd);
                if (f != null && !f.isBlank()
                        && !cmd.toLowerCase(Locale.ROOT).contains(f)
                        && !full.toLowerCase(Locale.ROOT).contains(f)) {
                    continue;
                }
                JsonObject o = new JsonObject();
                o.addProperty("pid", ph.pid());
                String name = Path.of(cmd).getFileName() == null ? cmd : Path.of(cmd).getFileName().toString();
                o.addProperty("name", name);
                o.addProperty("command", full.length() > 240 ? full.substring(0, 240) + "…" : full);
                o.addProperty("running", ph.isAlive());
                ph.parent().ifPresent(p -> { o.addProperty("ppid", p.pid()); });
                procs.add(o);
                if (procs.size() >= max) break;
            }
            out.add("processes", procs);
            out.addProperty("note", "进程列表通过 JDK ProcessHandle 在进程内获取（未启动 ps/tasklist 外部命令）。");
        }
        if (out.size() == 0) {
            return "请至少提供 ports 或 processFilter 中的一个参数。";
        }
        return out.toString();
    }

    private static String probePort(int port) {
        // 先尝试连一下本机 loopback（如果有监听说明确实对外在服务）
        try (java.net.Socket socket = new java.net.Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 300);
            return "in_use (loopback connect ok)";
        } catch (IOException ignored) {
            // 连不上再 bind 判断是真空闲还是绑在其它网卡上
        }
        try (ServerSocket ss = new ServerSocket()) {
            ss.setReuseAddress(false);
            ss.bind(new InetSocketAddress(port));
            return "free";
        } catch (BindException e) {
            return "in_use (bound on non-loopback interface or bind denied)";
        } catch (IOException e) {
            return "unknown: " + e.getMessage();
        }
    }

    /// Linux 下纯 Java 读 /proc/net/tcp(6) 找到监听 socket inode，再扫 /proc/<pid>/fd 符号链接匹配 inode。
    /// 找不到权限或失败返回 null，不报错也不调用 lsof/ss。
    private static Long findLinuxPortOwner(int port) {
        try {
            Path procTcp = Path.of("/proc/net/tcp");
            if (!Files.isReadable(procTcp)) return null;
            String hexPort = String.format("%04X", port);
            List<String> inodes = new ArrayList<>();
            for (String line : Files.readAllLines(procTcp)) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length > 9 && parts[1].endsWith(":" + hexPort) && "0A".equals(parts[3])) {
                    inodes.add(parts[9]);
                }
            }
            if (inodes.isEmpty()) return null;
            for (ProcessHandle ph : ProcessHandle.allProcesses().toList()) {
                Path fdDir = Path.of("/proc", String.valueOf(ph.pid()), "fd");
                if (!Files.isDirectory(fdDir)) continue;
                try (var stream = Files.list(fdDir)) {
                    for (Path fd : stream.toList()) {
                        try {
                            String link = Files.readSymbolicLink(fd).toString();
                            for (String ino : inodes) {
                                if (link.equals("socket:[" + ino + "]")) return ph.pid();
                            }
                        } catch (IOException ignored) {
                        }
                    }
                } catch (IOException | SecurityException ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }
}
