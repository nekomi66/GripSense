# GripSense 左右手 / 握姿文献清单（56 篇）

整理日期：2026-12-28。用途：智能握姿（触摸轨迹 + IMU + 个人校准模板）。

**先说清一个关键事实：论文数量 ≠ 可训练数据量。** 这 56 篇里，绝大多数只发表了
方法与准确率，没有公开带左右手标签的原始数据；少数公开数据集要么没有左右标签，
要么传感器在普通 Android 上拿不到（如原始电容图像）。因此本次真正用于训练的
仍是 PeerJ CS-487 的公开数据（见 README.md）；其余论文的价值是特征设计、
状态机/换手检测、个人模板优先于通用模型等设计依据。把没有标签的数据硬凑进
训练集只会污染模型，这正是 v9 修复要避免的问题。

数据可用性标记：【可训练】有公开带标签数据且本机可用；【公开但不适用】
数据公开但无左右标签或传感器不可得；【仅方法】无公开原始数据（或需向作者索取）。

## A. 直接判左右手 / 握姿（核心）

1. Fernández et al. 2021. Implicit detection of user handedness in touchscreen
   devices through interaction analysis. PeerJ Comput. Sci. 7:e487.
   DOI:10.7717/peerjcs.487【可训练】174 人点击+滑动，CC-BY，本次训练数据来源。
2. Guo et al. 2016. Recognizing the Operating Hand and the Hand-Changing
   Process for User Interface Adjustment on Smartphones. Sensors 16(8):1314.
   DOI:10.3390/s16081314【仅方法】轨迹特征判手 94.1%，IMU 片段判换手 93.9%。
3. Guo et al. 2015. Recognizing the Operating Hand from Touchscreen Traces on
   Smartphones. KSEM 2015. DOI:10.1007/978-3-319-25159-2_19【仅方法】上文前身。
4. Goel, Wobbrock & Patel 2012. GripSense: Using Built-In Sensors to Detect
   Hand Posture and Pressure on Commodity Mobile Phones. UIST '12.
   DOI:10.1145/2380116.2380184【仅方法】触摸尺寸+旋转+滑动弧线，84.3%。
5. Goel et al. 2013. ContextType: Using Hand Posture Information to Improve
   Mobile Touch Screen Text Entry. CHI '13. DOI:10.1145/2470654.2481386【仅方法】
6. Löchtefeld et al. 2015. Detecting Users Handedness for Ergonomic Adaptation
   of Mobile User Interfaces. MUM '15. DOI:10.1145/2836041.2836066
   【仅方法】解锁过程传感器 kNN/DTW，98.51%（受控、用户专属）。
7. Avery et al. 2019. Holding Patterns: Detecting Handedness With a Moving
   Smartphone at Pickup. IHM '19. DOI:10.1145/3366550.3372253
   【仅方法】拿起手机 IMU+个人 DTW 模板 83.6%；通用阈值近随机——个人校准的理由。
8. Hörschinger, Kurz & Sonnleitner 2024. Know Your Grip: Real-Time Holding
   Posture Recognition for Smartphones. Electronics 13(23):4596.
   DOI:10.3390/electronics13234596【仅方法】IMU 点击前后窗口，四种握姿 95.7%；
   仅 9 名志愿者，数据需向通讯作者索取。
9. Hörschinger, Kurz & Sonnleitner 2023. Towards Self-Adaptive User Interfaces
   by Holding Posture Recognition for Smartphones. ADAPTIVE 2023.【仅方法】89.3%。
10. Park & Ogawa 2015. A Study on Grasp Recognition Independent of Users'
    Situations Using Built-in Sensors of Smartphones. UIST '15 Adjunct.【仅方法】
11. Lim et al. 2021. HandyTrak: Recognizing the Holding Hand on a Commodity
    Smartphone from Body Silhouette Images. UIST '21.
    DOI:10.1145/3472749.3474817【仅方法】前置摄像头轮廓，89%；隐私/功耗不适合来电场景。
12. Zhang et al. 2022. ReflecTouch: Detecting Grasp Posture of Smartphone Using
    Corneal Reflection Images. CHI '22. DOI:10.1145/3491102.3517440【仅方法】六握姿 85%。
13. Yu et al. 2019. HandSee: Enabling Full Hand Interaction on Smartphones with
    Front Camera-based Stereo Vision. CHI '19. DOI:10.1145/3290605.3300935【仅方法】
14. Cheng et al. 2013. iRotateGrasp: Automatic Screen Rotation based on Grasp
    of Mobile Devices. CHI '13.【仅方法】44 个电容传感器原型，普通手机无此硬件。
15. Wimmer & Boring 2009. HandSense: Discriminating Different Ways of Grasping
    and Holding a Tangible User Interface. TEI '09.【仅方法】侧边电容判左右，约 80%。
16. Wimmer 2011. Grasp Sensing for Human-Computer Interaction. TEI '11.【仅方法】综述/框架。
17. Hinckley et al. 2016. Pre-Touch Sensing for Mobile Interaction. CHI '16.
    DOI:10.1145/2858036.2858095【仅方法】自电容预触摸+边缘握持，硬件不可得。
18. Le, Mayer & Henze 2019. Investigating the Feasibility of Finger
    Identification on Capacitive Touchscreens using Deep Learning. IUI '19.
    DOI:10.1145/3301275.3302295【公开但不适用】CapFingerId 455,709 张电容图像公开，
    左右拇指 >92%，但需改内核读原始电容图，普通 Android/Shizuku 拿不到。
19. Le et al. 2017. A Smartphone Prototype for Touch Interaction on the Whole
    Device Surface. MobileHCI '17. DOI:10.1145/3098279.3122143【仅方法】全表面电容原型。
20. Noor et al. 2014. 28 Frames Later: Predicting Screen Touches from
    Back-of-Device Grip Changes. CHI '14.【仅方法】背部电容阵列预测触点。
21. Negulescu & McGrenere 2015. Grip Change as an Information Side Channel for
    Mobile Touch Interaction. CHI '15.【仅方法】标准运动传感器检测握持变化/倾斜。
22. Xiao et al. 2021. BackTrack: 2D Back-of-device Interaction Through Front
    Touchscreen. CHI '21.【仅方法】背部手指轨迹，硬件附件。

## B. 触摸轨迹 / IMU 行为数据与数据集（特征与评估方法）

23. Frank et al. 2013. Touchalytics: On the Applicability of Touchscreen Input
    as a Behavioral Biometric for Continuous Authentication. IEEE TIFS 8(1).
    【公开但不适用】30 维触摸特征、数据曾公开，但标签是用户身份不是左右手。
24. Sitová et al. 2015. HMOG: A New Biometric Modality for Continuous
    Authentication of Smartphone Users. arXiv:1501.01199.
    【公开但不适用】100 人打字 IMU+触摸，无左右持机标签；适合练 IMU 微动特征。
25. Yang et al. 2014. A Multimodal Data Set for Evaluating Continuous
    Authentication Performance in Smartphones. SenSys '14.
    DOI:10.1145/2668332.2668366【公开但不适用】HMOG 数据集论文。
26. Belman et al. 2019. Insights from BB-MAS — A Large Dataset for Typing, Gait
    and Swipes of the Same Person on Desktop, Tablet and Phone. arXiv:1912.02736.
    【公开但不适用】117 人滑动/步态 IMU，无左右标签；适合练换手/运动片段检测。
27. Zaliva et al. 2015. Passive User Identification Using Sequential Analysis of
    Proximity Information in Touchscreen Usage Patterns.【仅方法】接近轨迹可判惯用手。
28. Häring, Reinhardt & Omlor 2018. Pick Me Up and I Will Tell You Who You Are:
    Analyzing Pick-Up Motions to Authenticate Users. PerCom '18.
    【仅方法】拿起手机的加速度/陀螺/旋转片段切分方法可借鉴。
29. Neverova et al. 2016. Learning Human Identity from Motion Patterns.
    IEEE Access. DOI:10.1109/ACCESS.2016.2557846【仅方法】1500 人日常 IMU，数据不公开。
30. Hao & Li 2016. Towards User Re-Authentication on Mobile Devices via
    On-Screen Keyboard (SafeKey).【仅方法】33 人点按行为。
31. Azenkot & Zhai 2012. Touch Behavior with Different Postures on Soft
    Smartphone Keyboards. MobileHCI '12. DOI:10.1145/2371574.2371612
    【仅方法】双拇指/单拇指/食指的触点偏移分布不同。
32. Yin et al. 2013. Making Touchscreen Keyboards Adaptive to Keys, Hand
    Postures, and Individuals: A Hierarchical Spatial Backoff Model Approach.
    CHI '13.【仅方法】在线姿态分类 86.4%；个人化回退模型思路与校准模板一致。
33. Henze, Rukzio & Boll 2011. 100,000,000 Taps: Analysis and Improvement of
    Touch Performance in the Large. MobileHCI '11. DOI:10.1145/2037373.2037395
    【仅方法】大规模触点系统性偏移。
34. Henze, Rukzio & Boll 2012. Observational and Experimental Investigation of
    Typing Behaviour using Virtual Keyboards on Mobile Devices. CHI '12.【仅方法】
35. Holz & Baudisch 2011. Understanding Touch. CHI '11.
    【仅方法】手指角度（pitch/roll/yaw）造成系统性触点偏移——左右手信号来源之一。
36. Holz & Baudisch 2010. The Generalized Perceived Input Point Model and How
    to Double Touch Accuracy by Extracting Fingerprints. UIST '10.【仅方法】

## C. 拇指可达域 / 单手交互 / 人机工效（先验与 UI 落点依据）

37. Bergstrom-Lehtovirta & Oulasvirta 2014. Modeling the Functional Area of the
    Thumb on Mobile Touchscreen Surfaces. CHI '14. DOI:10.1145/2556288.2557354
38. Boring et al. 2012. The Fat Thumb: Using the Thumb's Contact Size for
    Single-Handed Mobile Interaction. MobileHCI '12. DOI:10.1145/2371574.2371582
39. Parhi, Karlson & Bederson 2006. Target Size Study for One-Handed Thumb Use
    on Small Touchscreen Devices. MobileHCI '06.
40. Karlson & Bederson 2007. ThumbSpace: Generalized One-Handed Input for
    Touchscreen-Based Mobile Devices. INTERACT '07.
41. Karlson, Bederson & SanGiovanni 2005. AppLens and LaunchTile: Two Designs
    for One-Handed Thumb Use on Small Devices. CHI '05.
42. Karlson, Bederson & Contreras-Vidal 2007. Understanding One Handed Use of
    Mobile Devices. Handbook of Research on User Interface Design and
    Evaluation for Mobile Technology.
43. Trudeau et al. 2012. Thumb Motor Performance Varies with Thumb and Wrist
    Posture During Single-Handed Mobile Phone Use. J. Biomechanics 45(14).
    DOI:10.1016/j.jbiomech.2012.07.012
44. Trudeau et al. 2012. Thumb Motor Performance Varies by Movement Orientation,
    Direction, and Device Size During Single-Handed Mobile Phone Use.
    Human Factors 54(1). DOI:10.1177/0018720811423660
45. Lee, Cha & Ji 2019. Investigating Smartphone Touch Area with One-Handed
    Interaction: Effects of Target Distance and Direction on Touch Behaviors.
    Int. J. Human-Computer Interaction 35(16). DOI:10.1080/10447318.2018.1554320
46. Lin & Lin 2015. A Study of Hand Anthropometry and Touchscreen Size of
    Smartphones. HIMI '15. DOI:10.1007/978-3-319-20612-7_58
47. Zhu & Li 2016. An Ergonomic Study on Influence of Touch-screen Phone Size on
    Single-hand Operation Performance. MATEC Web of Conferences 40.
    DOI:10.1051/matecconf/20164009001
48. Li, Fu & Zhu 2016. BezelCursor: Bezel-Initiated Cursor for One-Handed Target
    Acquisition on Mobile Touch Screens. Int. J. Mobile HCI 8(1).
    DOI:10.4018/IJMHCI.2016010101
49. Esteves et al. 2022. One-handed Input for Mobile Devices via Motion Matching
    and Orbits Controls. Proc. ACM IMWUT 6(2).
50. Onishi, Shizuki & Tanaka 2015. Investigation of Transferring Touch Events for
    Controlling a Mobile Device with a Large Touchscreen. HCII '15.
    DOI:10.1007/978-3-319-20916-6_24
51. Hakka & Ando 2019. Pressure-Based One-Handed Interaction Technique for Large
    Smartphones Using Cursor. Asian CHI Symposium '19.
52. Chang et al. 2015. Understanding Users' Touch Behavior on Large Mobile
    Touch-Screens and Assisted Targeting by Tilting Gesture. CHI '15.
53. Corsten et al. 2019. ForceRay: Extending Thumb Reach via Force Input
    Stabilizes Device Grip for Mobile Touch Input. CHI '19.
54. Lai & Zhang 2015. ExtendedThumb: A Target Acquisition Approach for
    One-Handed Interaction With Touch-Screen Mobile Phones. IEEE Trans.
    Human-Machine Systems.
55. HeadReach: Using Head Tracking to Increase Reachability on Mobile Touch
    Devices. CHI '20. DOI:10.1145/3313831.3376868
56. Bergstrom-Lehtovirta, Oulasvirta & Brewster 2011. The Effects of Walking
    Speed on Target Acquisition on a Touchscreen Interface. MobileHCI '11.
    （行走状态下触点分布变化，提示 IMU 门控需考虑运动状态。）

## 对 GripSense 的结论

- 通用模型只能做冷启动先验：Avery 等证明通用静态阈值近随机，个人模板明显更好；
  这与 v9「校准模板优先、通用模型不许污染模板」的设计一致。
- 触摸通道最有信息量的是落点 x 分布 + 轨迹弧线方向/曲率（Guo、Fernández、
  GripSense 三家一致）；单条轨迹约九成，多条聚合才可靠，必须弃权区+衰减累加。
- IMU 通道适合判「换手事件」和点击前后的握姿微动（Guo、Hörschinger、HMOG），
  不适合单独用静态 roll 硬判左右——静态角度受个人握法差异支配。
- 真正缺的是带左右标签、现代大屏手机、自然握持的公开数据；下一步若要提升，
  应在 App 内经用户同意采集自己的校准/纠正样本做个人微调，而不是再堆论文数量。
