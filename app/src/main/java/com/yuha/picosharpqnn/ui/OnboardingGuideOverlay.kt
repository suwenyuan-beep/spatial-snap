package com.yuha.picosharpqnn.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Text
import com.yuha.picosharpqnn.R

private data class OnboardingPageSpec(
    val title: String,
    val subtitle: String,
    val bullets: List<String>,
    @DrawableRes val drawableRes: Int
)

private val ONBOARDING_PAGES = listOf(
    OnboardingPageSpec(
        title = "2D 照片一键变 3D",
        subtitle = "图库浏览 · 无线传图 · 本地导入",
        bullets = listOf(
            "点击图库照片即可进入沉浸模式，端侧 AI 自动重建立体景深。",
            "支持同 Wi-Fi 下手机无线传图：可在「设置 → 下载手机伴侣 App」复制链接安装 Android 伴侣一键批量传图，或用手机浏览器访问设置页传图地址；也支持导入头盔本地相册。",
            "右上角带 3D 徽标的照片已完成重建，再次点击可瞬间秒开。"
        ),
        drawableRes = R.drawable.guide_step_2
    ),
    OnboardingPageSpec(
        title = "沉浸观影 · 左右手分工手势",
        subtitle = "直观交互 · 氛围特效 · 语音回忆",
        bullets = listOf(
            "左手捏合拖动：旋转 3D 画面视角，多角度欣赏前景立体细节。",
            "右手捏合拖动：在空间中自由移动照片位置，画面会自动朝向你。",
            "双手捏合开合：自由缩放大小；底部 Dock 栏支持 2D/3D 切换、粒子特效与语音文字回忆。"
        ),
        drawableRes = R.drawable.guide_step_3
    ),
    OnboardingPageSpec(
        title = "桌面立体相框（体积组件）",
        subtitle = "长按拖出 · 合并多图 · 自由拆合",
        bullets = listOf(
            "长按图库照片拖出，即可在桌面摆放独立 3D 立体相框，自动按照片比例适配宽度。",
            "单捏相框切换 3D / 2D 高清，双击相框直接进入全尺寸沉浸模式。",
            "拖入已有相框可合并多图，框内长按拖动可调整顺序，拖出框外则拆分为独立相框并自动缩回。"
        ),
        drawableRes = R.drawable.guide_step_4
    ),
    OnboardingPageSpec(
        title = "空间相册与轮播相框",
        subtitle = "主题编排 · 批量 3D · 桌面轮播",
        bullets = listOf(
            "在「相册」页创建主题相册，支持批量预生成 3D 与自由编排照片顺序。",
            "长按整本相册拖出，即可变成桌面 3D 轮播相框，底部可切换上/下一张、自动轮播与随机播放。",
            "搭配柔和钢琴配乐与语音/文字回忆，打造专属你的空间记忆画廊。"
        ),
        drawableRes = R.drawable.guide_step_5
    ),
    OnboardingPageSpec(
        title = "空间手势拍照",
        subtitle = "左右手比 V 快门 · 空间留影 · 随时转 3D",
        bullets = listOf(
            "点击主界面底部「空间拍照」进入沉浸拍摄模式，左手或右手比出 V（剪刀手）即可触发高清拍照。",
            "拍下的照片会实时悬浮留在前方空间中，支持左手捏合旋转、右手捏合移动与双手缩放。",
            "可连续拍摄多张留影，点击底部返回按钮回到主界面后，随时将刚拍的照片一键生成 3D 立体画面。"
        ),
        drawableRes = R.drawable.guide_step_6
    )
)

@Composable
fun OnboardingGuideOverlay(
    initialPage: Int = 0,
    readyDlcCount: Int,
    isModelReady: Boolean,
    onOpenModelDownload: () -> Unit,
    onFinish: () -> Unit
) {
    var page by remember(initialPage) {
        mutableIntStateOf(initialPage.coerceIn(0, ONBOARDING_PAGES.lastIndex))
    }
    val spec = ONBOARDING_PAGES[page]

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(26.dp))
            .background(Color(0xC207080C))
            .clickable { /* consume backdrop click */ },
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .width(670.dp)
                .height(460.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0xF51D2330), Color(0xF2121620))
                    )
                )
                .border(1.dp, SpatialGlassBorderColor, RoundedCornerShape(22.dp))
                .padding(horizontal = 22.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color(0x2E38BDF8))
                            .border(0.8.dp, Color(0x8838BDF8), RoundedCornerShape(999.dp))
                            .padding(horizontal = 10.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = "新手引导 · ${page + 1}/${ONBOARDING_PAGES.size}",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFFBAE6FD)
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 88.dp, minHeight = 44.dp)
                        .clickable { onFinish() },
                    contentAlignment = Alignment.CenterEnd
                ) {
                    Box(
                        modifier = Modifier
                            .height(36.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color(0x38FFFFFF))
                            .border(1.dp, Color(0x55FFFFFF), RoundedCornerShape(999.dp))
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "跳过",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White
                        )
                    }
                }
            }

            // Body: Left 3D rendered illustration + Right guide bullets
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .width(228.dp)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color(0xFF141824))
                        .border(1.dp, Color(0x3DFFFFFF), RoundedCornerShape(18.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        painter = painterResource(id = spec.drawableRes),
                        contentDescription = spec.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(
                                text = spec.title,
                                fontSize = 20.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                            Text(
                                text = spec.subtitle,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = Color(0xFFE7C882)
                            )
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            spec.bullets.forEachIndexed { idx, line ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .padding(top = 2.dp)
                                            .size(20.dp)
                                            .clip(CircleShape)
                                            .background(Color(0x2B38BDF8))
                                            .border(0.8.dp, Color(0x8838BDF8), CircleShape),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "${idx + 1}",
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color(0xFFBAE6FD)
                                        )
                                    }
                                    Text(
                                        text = line,
                                        fontSize = 12.5.sp,
                                        lineHeight = 18.sp,
                                        color = Color(0xFFE5E0DA),
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Footer: Progress dots + navigation buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    for (i in ONBOARDING_PAGES.indices) {
                        val active = i == page
                        Box(
                            modifier = Modifier
                                .height(8.dp)
                                .width(if (active) 24.dp else 8.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(if (active) Color(0xFF38BDF8) else Color(0x4DFFFFFF))
                                .clickable { page = i }
                        )
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (page > 0) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0x24FFFFFF))
                                .border(0.8.dp, Color(0x3DFFFFFF), RoundedCornerShape(12.dp))
                                .clickable { page = (page - 1).coerceAtLeast(0) }
                                .padding(horizontal = 15.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = "上一步",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White
                            )
                        }
                    }

                    if (page == ONBOARDING_PAGES.lastIndex && !isModelReady) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0x36F59E0B))
                                .border(0.9.dp, Color(0xAAFBBF24), RoundedCornerShape(12.dp))
                                .clickable { onOpenModelDownload() }
                                .padding(horizontal = 14.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = "去下载 SHARP",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFFFDE68A)
                            )
                        }
                    }

                    val isLast = page == ONBOARDING_PAGES.lastIndex
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (isLast) Color(0xE6059669) else Color(0xE60284C7))
                            .border(
                                1.dp,
                                if (isLast) Color(0xFF34D399) else Color(0xFF38BDF8),
                                RoundedCornerShape(12.dp)
                            )
                            .clickable {
                                if (isLast) {
                                    onFinish()
                                } else {
                                    page = (page + 1).coerceAtMost(ONBOARDING_PAGES.lastIndex)
                                }
                            }
                            .padding(horizontal = 18.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = if (isLast) "开始体验" else "下一步",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                    }
                }
            }
        }
    }
}
