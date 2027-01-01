#ifndef FXCMV1_FAKE_H
#define FXCMV1_FAKE_H

// FXCM 空壳模型（用户提供思路，2026-08-28）
//
// 真身 fxcmv1.cpp 是 cmix 最重的模型：光 cmC2 九张哈希表就 ~1GB 内存，
// 另有 431 路 mixer 输入。手机上无论怎么降 PAQ8/PPMD 参数都救不回来。
//
// 架空方案：Predict 恒返 0.5（对 mixer 是常数输入，权重自适应趋零），
// Perceive/ByteUpdate 全空操作。压缩率损失可接受（cmix 还有 LSTM/PAQ8/
// PPMD/Word/Match 等一票模型），内存立省 ~1GB，速度大幅提升。
//
// 兼容性：Predictor::GetNumModels() 按 NumOutputs() 求和，本壳恰 1 路输出，
// mixer 输入索引与调用约定完全对齐，无需改 predictor 其他逻辑。

#include "model.h"

class FXCM : public Model {
 public:
  FXCM() : Model(1) {}   // outputs_ 初始化为 (0.5, 1)
  // Predict()/NumOutputs()/Perceive()/ByteUpdate() 全部用基类默认实现
};

#endif
