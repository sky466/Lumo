package com.letvcast.player;

import java.io.IOException;

import jcifs.smb.SmbRandomAccessFile;

/**
 * SMB1（jcifs）句柄适配器，只用于十几年不升级的老 NAS。
 */
public class Smb1Handle implements SmbHandle {

    private final SmbRandomAccessFile raf;
    private final long size;
    private boolean closed;

    public Smb1Handle(SmbRandomAccessFile raf, long size) {
        this.raf = raf;
        this.size = Math.max(0, size);
    }

    @Override
    public synchronized int read(byte[] buf, int off, int len) throws IOException {
        if (closed) throw new IOException("文件已关闭");
        if (buf == null || off < 0 || len < 0 || off + len > buf.length) {
            throw new IndexOutOfBoundsException("read 范围不合法");
        }
        if (len == 0) return 0;
        int n = raf.read(buf, off, len);
        return n <= 0 ? -1 : n;
    }

    @Override
    public synchronized void seek(long pos) throws IOException {
        if (closed) throw new IOException("文件已关闭");
        raf.seek(Math.max(0, pos));
    }

    @Override
    public long size() {
        return size;
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            raf.close();
        } catch (Throwable ignored) {
        }
    }
}
