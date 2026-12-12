package io.github.truscdo.foldbackup.core.archive;

import io.github.truscdo.foldbackup.core.store.SourceMetadata;

/** 基准中的一个 Region 条目：路径、内容哈希、解压后大小与源元数据。 */
record RegionInfo(String filename, String contentHash, long sizeUncompressed, SourceMetadata metadata) {
    RegionInfo {
        metadata = metadata == null ? SourceMetadata.empty() : metadata;
    }
}
