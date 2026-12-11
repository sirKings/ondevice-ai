import ConsumerCore
import Dispatch
import Darwin

@main
enum ConsumerMain {
    static func main() async {
        guard CommandLine.arguments.count == 3 else {
            fputs("Pass the authored tokens.onnx path and separately installed pinned Qwen model path.\n", stderr)
            exit(2)
        }
        let onnxModelPath = CommandLine.arguments[1]
        let textModelPath = CommandLine.arguments[2]
        let code: Int32 = await withCheckedContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                let baseline = IosConsumerKt.runAcceptance(modelPath: onnxModelPath)
                print(baseline)
                fflush(stdout)
                guard baseline == "KMP_IOS_NATIVE_CONSUMER_PASS" else {
                    continuation.resume(returning: 1)
                    return
                }
                let result = TrainedLiteRtConsumerKt.runTrainedLiteRtAcceptance(
                    onnxModelPath: onnxModelPath,
                    textModelPath: textModelPath
                )
                print(result)
                fflush(stdout)
                continuation.resume(returning: result == "KMP_IOS_TRAINED_LITERT_ONNX_PASS" ? 0 : 1)
            }
        }
        exit(code)
    }
}
