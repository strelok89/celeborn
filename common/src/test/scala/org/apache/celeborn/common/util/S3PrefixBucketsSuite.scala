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

import java.nio.file.Files

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{FileSystem, Path}

import org.apache.celeborn.CelebornFunSuite
import org.apache.celeborn.common.CelebornConf

class S3PrefixBucketsSuite extends CelebornFunSuite {

  test("bucket names have a fixed width and are recognized") {
    assert(S3PrefixBuckets.bucketNames(1) == Seq("0"))
    assert(S3PrefixBuckets.bucketNames(16) == (0 until 16).map(Integer.toHexString))
    assert(S3PrefixBuckets.bucketNames(17).head == "00")
    assert(S3PrefixBuckets.bucketNames(4096).last == "fff")
    S3PrefixBuckets.bucketNames(4096).foreach(b => assert(S3PrefixBuckets.isBucketName(b)))
    Seq("", "0000", "0A", "g", "application_1_1", "spark-1").foreach { name =>
      assert(!S3PrefixBuckets.isBucketName(name), name)
    }
    intercept[IllegalArgumentException](S3PrefixBuckets.bucketOf(0, "app", 0, "0-0-0"))
    intercept[IllegalArgumentException](S3PrefixBuckets.bucketOf(4097, "app", 0, "0-0-0"))
  }

  test("files of one shuffle spread over all buckets, deterministically") {
    val buckets = (0 until 16000).map(p => S3PrefixBuckets.bucketOf(16, "app", 0, s"$p-0-0"))
    assert(buckets.toSet == S3PrefixBuckets.bucketNames(16).toSet)
    // No bucket gets more than twice its fair share.
    assert(buckets.groupBy(identity).values.map(_.size).max < 2 * 16000 / 16)
    assert(S3PrefixBuckets.bucketOf(16, "app", 0, "7-0-0") ==
      S3PrefixBuckets.bucketOf(16, "app", 0, "7-0-0"))
  }

  test("the config accepts 0 to 4096 buckets") {
    val conf = new CelebornConf()
    assert(conf.s3PrefixHashBuckets == 0)
    assert(conf.set(CelebornConf.S3_PREFIX_HASH_BUCKETS.key, "64").s3PrefixHashBuckets == 64)
    Seq("-1", "4097").foreach { value =>
      intercept[IllegalArgumentException] {
        new CelebornConf().set(CelebornConf.S3_PREFIX_HASH_BUCKETS.key, value).s3PrefixHashBuckets
      }
    }
  }

  test("shuffle dirs cover the legacy layout and every bucket") {
    val work = new Path("s3a://bucket/dir/celeborn-worker/shuffle_data")
    assert(S3PrefixBuckets.shuffleDirs(work, 0, "app", 3) == Seq(new Path(work, "app/3")))
    val dirs = S3PrefixBuckets.shuffleDirs(work, 16, "app", 3)
    assert(dirs.size == 17)
    assert(dirs.head == new Path(work, "app/3"))
    assert(dirs.contains(new Path(work, "a/app/3")))
  }

  test("recovered paths may use any bucket, but nothing else") {
    val work = new Path("s3a://bucket/dir/celeborn-worker/shuffle_data")
    def check(path: String, allowBuckets: Boolean = true): Boolean =
      S3PrefixBuckets.isShuffleFilePath(path, work, allowBuckets, "app", 3, "0-0-0")
    assert(check(s"$work/app/3/0-0-0", allowBuckets = false))
    assert(check(s"$work/app/3/0-0-0"))
    assert(check(s"$work/a/app/3/0-0-0"))
    assert(check(s"$work/ff/app/3/0-0-0"))
    assert(!check(s"$work/a/app/3/0-0-0", allowBuckets = false))
    assert(!check(s"$work/other/app/3/0-0-0"))
    assert(!check(s"$work/a/b/app/3/0-0-0"))
    assert(!check(s"$work/a/app/4/0-0-0"))
    assert(!check(s"$work/a/other/3/0-0-0"))
    assert(!check(s"s3a://bucket/elsewhere/a/app/3/0-0-0"))
    assert(!check("0-0-0"))
  }

  test("app dirs are found in the legacy layout and inside buckets") {
    val root = Files.createTempDirectory("s3-prefix-buckets")
    try {
      val fs = FileSystem.getLocal(new Configuration())
      val work = new Path(root.toUri.toString, "shuffle_data")
      Seq("app-1/0", "app-2/0", "0/app-1/0", "f/app-3/1", "f/app-1/2").foreach { dir =>
        fs.mkdirs(new Path(work, dir))
      }
      val found = S3PrefixBuckets.appDirs(fs, work, () => true).toSeq
      assert(found.map(p => s"${p.getParent.getName}/${p.getName}").toSet == Set(
        "shuffle_data/app-1",
        "shuffle_data/app-2",
        "0/app-1",
        "f/app-3",
        "f/app-1"))
      assert(S3PrefixBuckets.appDirs(fs, work, () => false).isEmpty)

      val ofApp = S3PrefixBuckets.appDirsOf(fs, work, "app-1")
      assert(ofApp.head == new Path(work, "app-1"))
      assert(ofApp.toSet == Set(
        new Path(work, "app-1"),
        new Path(work, "0/app-1"),
        new Path(work, "f/app-1")))
      assert(S3PrefixBuckets.appDirsOf(fs, new Path(work, "missing"), "app-1") ==
        Seq(new Path(work, "missing/app-1")))
    } finally JavaUtils.deleteRecursively(root.toFile)
  }
}
