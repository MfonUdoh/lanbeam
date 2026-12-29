import AudioToolbox
import CoreMedia
import Foundation

enum AudioConverter {
    /// Converts ScreenCaptureKit audio CMSampleBuffer (Float32 planar or interleaved, or Int16)
    /// into interleaved signed 16-bit little-endian stereo PCM suitable for Android AudioTrack.
    static func toInt16StereoPCM(_ sampleBuffer: CMSampleBuffer) -> Data? {
        guard let formatDesc = CMSampleBufferGetFormatDescription(sampleBuffer),
              let asbdPtr = CMAudioFormatDescriptionGetStreamBasicDescription(formatDesc) else {
            return nil
        }

        let asbd = asbdPtr.pointee
        let numSamples = CMSampleBufferGetNumSamples(sampleBuffer)
        guard numSamples > 0 else { return nil }

        let isFloat = (asbd.mFormatFlags & kAudioFormatFlagIsFloat) != 0
        let isNonInterleaved = (asbd.mFormatFlags & kAudioFormatFlagIsNonInterleaved) != 0
        let channels = Int(asbd.mChannelsPerFrame)
        guard channels >= 1 else { return nil }

        var bufferListSizeNeeded = 0
        CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(
            sampleBuffer,
            bufferListSizeNeededOut: &bufferListSizeNeeded,
            bufferListOut: nil,
            bufferListSize: 0,
            blockBufferAllocator: nil,
            blockBufferMemoryAllocator: nil,
            flags: 0,
            blockBufferOut: nil
        )
        guard bufferListSizeNeeded > 0 else { return nil }

        let rawABL = UnsafeMutableRawPointer.allocate(
            byteCount: bufferListSizeNeeded,
            alignment: MemoryLayout<AudioBufferList>.alignment
        )
        defer { rawABL.deallocate() }

        let ablPtr = rawABL.bindMemory(to: AudioBufferList.self, capacity: 1)
        var blockBuffer: CMBlockBuffer?
        let status = CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(
            sampleBuffer,
            bufferListSizeNeededOut: nil,
            bufferListOut: ablPtr,
            bufferListSize: bufferListSizeNeeded,
            blockBufferAllocator: kCFAllocatorDefault,
            blockBufferMemoryAllocator: kCFAllocatorDefault,
            flags: kCMSampleBufferFlag_AudioBufferList_Assure16ByteAlignment,
            blockBufferOut: &blockBuffer
        )
        guard status == noErr else { return nil }

        let buffers = UnsafeMutableAudioBufferListPointer(ablPtr)
        var outData = Data(count: numSamples * 2 * MemoryLayout<Int16>.size)

        outData.withUnsafeMutableBytes { outRaw in
            let outInt16 = outRaw.bindMemory(to: Int16.self)

            if isFloat && isNonInterleaved {
                guard let leftRaw = buffers.first?.mData else { return }
                let left = leftRaw.assumingMemoryBound(to: Float.self)
                let right: UnsafePointer<Float> = (buffers.count >= 2 && buffers[1].mData != nil)
                    ? UnsafePointer(buffers[1].mData!.assumingMemoryBound(to: Float.self))
                    : UnsafePointer(left)

                for i in 0..<numSamples {
                    outInt16[i * 2] = floatToInt16(left[i])
                    outInt16[i * 2 + 1] = floatToInt16(right[i])
                }
            } else if isFloat && !isNonInterleaved {
                guard let srcRaw = buffers.first?.mData else { return }
                let src = srcRaw.assumingMemoryBound(to: Float.self)
                for i in 0..<numSamples {
                    let l = src[i * channels]
                    let r = channels >= 2 ? src[i * channels + 1] : l
                    outInt16[i * 2] = floatToInt16(l)
                    outInt16[i * 2 + 1] = floatToInt16(r)
                }
            } else if asbd.mBitsPerChannel == 16 && !isNonInterleaved {
                guard let srcRaw = buffers.first?.mData else { return }
                let src = srcRaw.assumingMemoryBound(to: Int16.self)
                for i in 0..<numSamples {
                    let l = src[i * channels]
                    let r = channels >= 2 ? src[i * channels + 1] : l
                    outInt16[i * 2] = l
                    outInt16[i * 2 + 1] = r
                }
            }
        }

        return outData
    }

    @inline(__always)
    private static func floatToInt16(_ sample: Float) -> Int16 {
        let clamped = max(-1.0, min(1.0, sample))
        return Int16(clamped * 32767.0)
    }
}
