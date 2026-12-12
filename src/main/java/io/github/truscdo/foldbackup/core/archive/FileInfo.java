package io.github.truscdo.foldbackup.core.archive;

import io.github.truscdo.foldbackup.core.store.SourceMetadata;

/** 基准中的一个非region文件条目：路径、内容哈希、解压后大小与源元数据。 */
record FileInfo(String filename, String sourceHash, long sizeUncompressed, SourceMetadata metadata) {
    FileInfo {
        metadata = metadata == null ? SourceMetadata.empty() : metadata;
    }
}
