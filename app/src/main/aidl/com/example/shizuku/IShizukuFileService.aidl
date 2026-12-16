package com.example.shizuku;

import android.os.Bundle;
import android.os.ParcelFileDescriptor;

interface IShizukuFileService {
    void destroy() = 16777114;

    Bundle verifyTargetAccess() = 1;
    boolean exists(String relativePath) = 2;
    boolean isFile(String relativePath) = 3;
    long fileSize(String relativePath) = 4;
    List<String> listEntries(String relativeDir) = 5;
    ParcelFileDescriptor openRead(String relativePath, String transferId) = 6;
    ParcelFileDescriptor openWrite(String relativePath, String transferId) = 7;
    long awaitTransfer(String transferId) = 8;
    boolean deleteFile(String relativePath) = 9;
    long availableTargetBytes() = 10;
    Bundle checkPackageRunning(String packageName) = 11;
    Bundle verifyTargetAccessForPackage(String packageName) = 12;
    Bundle inspectGameDestination(String packageName) = 13;
    Bundle healthCheck() = 14;
}
