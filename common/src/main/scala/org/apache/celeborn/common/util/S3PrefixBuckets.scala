/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.celeborn.common.util

import java.io.IOException
import java.nio.charset.StandardCharsets

import scala.util.hashing.MurmurHash3

import org.apache.hadoop.fs.{FileStatus, FileSystem, Path}

import org.apache.celeborn.common.internal.Logging

/**
 * Hashed key prefixes for S3 shuffle files, see celeborn.storage.s3.prefixHashBuckets.
 * With buckets, a shuffle directory is <working dir>/<bucket>/<appId>/<shuffleId>.
 */
object S3PrefixBuckets extends Logging {
  val MAX_BUCKETS = 4096

  private val BUCKET_NAME = "[0-9a-f]{1,3}".r

  /** Whether a child of the working dir is a bucket rather than an application directory. */
  def isBucketName(name: String): Boolean = BUCKET_NAME.pattern.matcher(name).matches()

  def bucketNames(buckets: Int): Seq[String] = (0 until buckets).map(format(buckets, _))

  def bucketOf(buckets: Int, appId: String, shuffleId: Int, fileName: String): String = {
    checkBuckets(buckets)
    val key = s"$appId/$shuffleId/$fileName".getBytes(StandardCharsets.UTF_8)
    format(buckets, Math.floorMod(MurmurHash3.bytesHash(key), buckets))
  }

  /** Directories that may hold files of a shuffle: the legacy one, then one per bucket. */
  def shuffleDirs(workingDir: Path, buckets: Int, appId: String, shuffleId: Int): Seq[Path] =
    new Path(workingDir, s"$appId/$shuffleId") +:
      bucketNames(buckets).map(b => new Path(workingDir, s"$b/$appId/$shuffleId"))

  /**
   * Whether a recovered file path is <workingDir>/<appId>/<shuffleId>/<name>, or, when buckets
   * are allowed, <workingDir>/<bucket>/<appId>/<shuffleId>/<name> with any bucket, so that a
   * checkpoint survives a change of prefixHashBuckets.
   */
  def isShuffleFilePath(
      filePath: String,
      workingDir: Path,
      allowBuckets: Boolean,
      appId: String,
      shuffleId: Int,
      name: String): Boolean = {
    val relative = s"$appId/$shuffleId/$name"
    filePath == new Path(workingDir, relative).toString || allowBuckets && {
      val bucketDir = Option(new Path(filePath).getParent)
        .flatMap(p => Option(p.getParent)).flatMap(p => Option(p.getParent))
      bucketDir.exists { dir =>
        isBucketName(dir.getName) && String.valueOf(dir.getParent) == workingDir.toString &&
        filePath == new Path(dir, relative).toString
      }
    }
  }

  /**
   * Application directories below a working dir: its children, except that bucket children
   * are replaced by their own children.
   */
  def appDirs(fs: FileSystem, workingDir: Path, keepRunning: () => Boolean): Iterator[Path] = {
    def list(dir: Path): Iterator[Path] = {
      val iter = fs.listStatusIterator(dir)
      new Iterator[Path] {
        override def hasNext: Boolean = keepRunning() && iter.hasNext
        override def next(): Path = iter.next().getPath
      }
    }
    val children = fs.listStatusIterator(workingDir)
    new Iterator[FileStatus] {
      override def hasNext: Boolean = keepRunning() && children.hasNext
      override def next(): FileStatus = children.next()
    }.flatMap { status =>
      if (status.isDirectory && isBucketName(status.getPath.getName)) list(status.getPath)
      else Iterator.single(status.getPath)
    }
  }

  /** Directories that may hold files of an application: the legacy one, then bucket ones. */
  def appDirsOf(fs: FileSystem, workingDir: Path, appId: String): Seq[Path] = {
    val buckets =
      try {
        fs.listStatus(workingDir).toSeq
          .filter(s => s.isDirectory && isBucketName(s.getPath.getName))
          .map(s => new Path(s.getPath, appId))
      } catch {
        case e: IOException =>
          logError(s"Failed to list prefix buckets of $workingDir.", e)
          Seq.empty
      }
    new Path(workingDir, appId) +: buckets
  }

  private def checkBuckets(buckets: Int): Unit =
    require(buckets > 0 && buckets <= MAX_BUCKETS, s"Invalid S3 prefix buckets $buckets")

  private def format(buckets: Int, bucket: Int): String = {
    checkBuckets(buckets)
    val width = Integer.toHexString(buckets - 1).length
    String.format(s"%0${width}x", Int.box(bucket))
  }
}
