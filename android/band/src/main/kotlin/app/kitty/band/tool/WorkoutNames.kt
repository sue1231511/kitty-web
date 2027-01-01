package app.kitty.band.tool

/**
 * 运动类型的中文名。编码是 Gadgetbridge 的 ActivityKind：小米的运动类型码经 XiaomiWorkoutType 对照后就是这些值，
 * 另有几种老式摘要直接写死的种类。没列到的编码写“其他运动”。
 */
internal val WORKOUT_NAMES: Map<Int, String> = mapOf(
    0x00000010 to "跑步",  // RUNNING
    0x00000020 to "走路",  // WALKING
    0x00000040 to "游泳",  // SWIMMING
    0x00000100 to "跑步机",  // TREADMILL
    0x00000200 to "锻炼",  // EXERCISE
    0x00000400 to "公开水域游泳",  // SWIMMING_OPENWATER
    0x00000800 to "室内单车",  // INDOOR_CYCLING
    0x00001000 to "椭圆机",  // ELLIPTICAL_TRAINER
    0x00002000 to "跳绳",  // JUMP_ROPING
    0x00004000 to "瑜伽",  // YOGA
    0x00008000 to "足球",  // SOCCER
    0x00010000 to "划船机",  // ROWING_MACHINE
    0x00020000 to "板球",  // CRICKET
    0x00040000 to "篮球",  // BASKETBALL
    0x00100000 to "羽毛球",  // BADMINTON
    0x00200000 to "力量训练",  // STRENGTH_TRAINING
    0x00400000 to "徒步",  // HIKING
    0x04000009 to "普拉提",  // PILATES
    0x0400000a to "泳池游泳",  // POOL_SWIM
    0x0400000b to "网球",  // TENNIS
    0x0400000d to "乒乓球",  // TABLE_TENNIS
    0x0400000e to "美式橄榄球",  // AMERICAN_FOOTBALL
    0x04000012 to "室内步行",  // INDOOR_WALKING
    0x04000014 to "滑雪",  // SKIING
    0x04000015 to "单板滑雪",  // SNOWBOARDING
    0x04000016 to "划船",  // ROWING
    0x04000020 to "高尔夫",  // GOLF
    0x04000024 to "钓鱼",  // FISHING
    0x04000026 to "攀岩",  // ROCK_CLIMBING
    0x0400002c to "滑冰",  // ICE_SKATING
    0x0400002f to "雪地摩托",  // SNOWMOBILING
    0x04000030 to "桨板",  // STAND_UP_PADDLEBOARDING
    0x04000033 to "滑水",  // WATER_SKIING
    0x04000034 to "皮划艇",  // KAYAKING
    0x04000035 to "漂流",  // RAFTING
    0x04000037 to "风筝冲浪",  // KITESURFING
    0x0400003a to "拳击",  // BOXING
    0x0400003c to "棒球",  // BASEBALL
    0x0400003d to "垒球",  // SOFTBALL
    0x04000040 to "赛车",  // AUTO_RACING
    0x04000045 to "高强度间歇训练",  // HIIT
    0x0400004a to "壁球",  // SQUASH
    0x04000056 to "曲棍球",  // HOCKEY
    0x04000058 to "排球",  // VOLLEYBALL
    0x0400005c to "舞蹈",  // DANCE
    0x0400005e to "自由训练",  // FREE_TRAINING
    0x04000060 to "自由搏击",  // KICKBOXING
    0x04000063 to "功能性训练",  // FUNCTIONAL_TRAINING
    0x04000064 to "体能训练",  // PHYSICAL_TRAINING
    0x04000065 to "跆拳道",  // TAEKWONDO
    0x04000068 to "空手道",  // KARATE
    0x04000069 to "击剑",  // FENCING
    0x0400006a to "核心训练",  // CORE_TRAINING
    0x0400006b to "剑道",  // KENDO
    0x0400006c to "单杠",  // HORIZONTAL_BAR
    0x0400006f to "交叉训练",  // CROSS_TRAINING
    0x04000070 to "仰卧起坐",  // SIT_UPS
    0x04000074 to "柔韧训练",  // FLEXIBILITY
    0x04000075 to "体操",  // GYMNASTICS
    0x04000078 to "战绳",  // BATTLE_ROPE
    0x04000080 to "哑铃",  // DUMBBELL
    0x04000081 to "肚皮舞",  // BELLY_DANCE
    0x04000082 to "爵士舞",  // JAZZ_DANCE
    0x04000083 to "拉丁舞",  // LATIN_DANCE
    0x04000084 to "芭蕾",  // BALLET
    0x04000085 to "街舞",  // STREET_DANCE
    0x04000086 to "尊巴",  // ZUMBA
    0x04000087 to "轮滑",  // ROLLER_SKATING
    0x04000088 to "武术",  // MARTIAL_ARTS
    0x04000089 to "太极",  // TAI_CHI
    0x0400008c to "飞镖",  // DARTS
    0x0400008d to "射箭",  // ARCHERY
    0x0400008e to "骑马",  // HORSE_RIDING
    0x0400008f to "放风筝",  // KITE_FLYING
    0x04000090 to "荡秋千",  // SWING
    0x04000091 to "爬楼梯",  // STAIRS
    0x04000093 to "摔跤",  // WRESTLING
    0x04000096 to "台球",  // BILLIARDS
    0x04000097 to "保龄球",  // BOWLING
    0x04000098 to "毽球",  // SHUTTLECOCK
    0x04000099 to "手球",  // HANDBALL
    0x0400009a to "躲避球",  // DODGEBALL
    0x0400009e to "沙滩足球",  // BEACH_SOCCER
    0x0400009f to "沙滩排球",  // BEACH_VOLLEYBALL
    0x040000a0 to "门球",  // GATEBALL
    0x040000a1 to "藤球",  // SEPAK_TAKRAW
    0x040000a2 to "帆船",  // SAILING
    0x040000a5 to "冰球",  // ICE_HOCKEY
    0x040000a6 to "冰壶",  // CURLING
    0x040000ac to "滑板",  // SKATEBOARDING
    0x040000af to "跑酷",  // PARKOUR
    0x040000b1 to "户外跑步",  // OUTDOOR_RUNNING
    0x040000b2 to "户外步行",  // OUTDOOR_WALKING
    0x040000b3 to "户外骑行",  // OUTDOOR_CYCLING
    0x040000b4 to "有氧组合操",  // AEROBIC_COMBO
    0x040000b5 to "健美操",  // AEROBICS
    0x040000b6 to "漫步机",  // AIR_WALKER
    0x040000b7 to "花样游泳",  // ARTISTIC_SWIMMING
    0x040000b8 to "交谊舞",  // BALLROOM_DANCE
    0x040000b9 to "小轮车",  // BMX
    0x040000ba to "桌游",  // BOARD_GAME
    0x040000bb to "地掷球",  // BOCCE
    0x040000bc to "霹雳舞",  // BREAKING
    0x040000bd to "桥牌",  // BRIDGE
    0x040000be to "搏击操",  // CARDIO_COMBAT
    0x040000bf to "跳棋",  // CHECKERS
    0x040000c0 to "国际象棋",  // CHESS
    0x040000c1 to "龙舟",  // DRAGON_BOAT
    0x040000c2 to "电子竞技",  // ESPORTS
    0x040000c3 to "蹼泳",  // FINSWIMMING
    0x040000c4 to "人造浪冲浪",  // FLOWRIDING
    0x040000c5 to "民族舞",  // FOLK_DANCE
    0x040000c6 to "飞盘",  // FRISBEE
    0x040000c7 to "五人制足球",  // FUTSAL
    0x040000c8 to "踢沙包",  // HACKY_SACK
    0x040000c9 to "嘻哈舞",  // HIP_HOP
    0x040000ca to "呼啦圈",  // HULA_HOOP
    0x040000cb to "室内健身",  // INDOOR_FITNESS
    0x040000cc to "室内滑冰",  // INDOOR_ICE_SKATING
    0x040000cd to "回力球",  // JAI_ALAI
    0x040000ce to "柔道",  // JUDO
    0x040000cf to "柔术",  // JUJITSU
    0x040000d0 to "团体操",  // MASS_GYMNASTICS
    0x040000d1 to "现代舞",  // MODERN_DANCE
    0x040000d2 to "泰拳",  // MUAY_THAI
    0x040000d3 to "双杠",  // PARALLEL_BARS
    0x040000d4 to "钢管舞",  // POLE_DANCE
    0x040000d5 to "竞走",  // RACE_WALKING
    0x040000d6 to "沙壶球",  // SHUFFLEBOARD
    0x040000d7 to "浮潜",  // SNORKELING
    0x040000d8 to "体感游戏",  // SOMATOSENSORY_GAME
    0x040000d9 to "动感单车",  // SPINNING
    0x040000da to "广场舞",  // SQUARE_DANCE
    0x040000db to "爬楼机",  // STAIR_CLIMBER
    0x040000dc to "踏步机",  // STEPPER
    0x040000dd to "拉伸",  // STRETCHING
    0x040000de to "桌上足球",  // TABLE_FOOTBALL
    0x040000df to "拔河",  // TUG_OF_WAR
    0x040000e0 to "墙球",  // WALL_BALL
    0x040000e1 to "水球",  // WATER_POLO
    0x040000e3 to "围棋",  // WEIQI
    0x040000ec to "雪车",  // BOBSLEIGH
    0x040000ed to "雪橇",  // SLEDDING
    0x040000f1 to "长途徒步",  // TREKKING
    0x040000f2 to "越野跑",  // TRAIL_RUN
    0x040000f3 to "上肢训练",  // UPPER_BODY
    0x040000ff to "下肢训练",  // LOWER_BODY
    0x04000100 to "杠铃",  // BARBELL
    0x04000101 to "铁人三项",  // TRIATHLON
    0x04000102 to "其他水上运动",  // OTHER_WATER_SPORTS
    0x04000103 to "其他冰雪运动",  // OTHER_WINTER_SPORTS
    0x04000104 to "摩托艇",  // POWERBOATING
    0x04000105 to "潜水",  // DIVING
    0x04000106 to "全地形车",  // ATV
    0x04000107 to "滑翔伞",  // PARAGLIDING
    0x04000109 to "举重",  // WEIGHTLIFTING
    0x0400010a to "硬拉",  // DEADLIFT
    0x0400010b to "波比跳",  // BURPEE
    0x0400010c to "腹部训练",  // ABS
    0x0400010d to "背部训练",  // BACK
    0x0400010e to "踏板操",  // STEP_AEROBICS
    0x0400010f to "马术",  // EQUESTRIAN
    0x04000110 to "田径运动",  // ATHLETICS
)

/** 睡眠分期的取值，与上游一致。 */
internal val STAGE_NAMES = arrayOf("没睡", "不详", "深睡", "浅睡", "快速眼动", "清醒")

/** 运动摘要里先说的几项：键、中文名、换算方式。 */
internal val WORKOUT_MAIN: List<Triple<String, String, String>> = listOf(
    Triple("activeSeconds", "时长", "duration"),
    Triple("distanceMeters", "距离", "meters"),
    Triple("active_calories", "活动热量", "kcal"),
    Triple("caloriesBurnt", "总热量", "kcal"),
    Triple("averageHR", "平均心率", "bpm"),
    Triple("maxHR", "最高心率", "bpm"),
    Triple("minHR", "最低心率", "bpm"),
    Triple("steps", "步数", "count"),
    Triple("averageKMPaceSeconds", "平均配速", "pace_km"),
    Triple("stepRateAvg", "平均步频", "spm"),
    Triple("stepRateMax", "最高步频", "spm"),
    Triple("ascentMeters", "爬升", "meters"),
    Triple("activityTotalDescent", "下降", "meters"),
    Triple("averageSpeed", "平均速度", "km_h"),
    Triple("maxSpeed", "最高速度", "km_h"),
    Triple("laps", "圈数", "count"),
    Triple("strokes", "划水次数", "count"),
    Triple("currentWorkoutLoad", "运动负荷", "plain"),
    Triple("recoveryTime", "恢复时间", "hours"),
    Triple("aerobicTrainingEffect", "有氧训练效果", "plain"),
    Triple("anaerobicTrainingEffect", "无氧训练效果", "plain"),
    Triple("vitality_gain", "活力值", "plain"),
    Triple("maximumOxygenUptake", "最大摄氧量", "plain"),
)

/** 其余常用键的中文名；没列到的键照原样输出。 */
internal val WORKOUT_FIELD_NAMES: Map<String, String> = mapOf(
    "xiaomiWorkoutType" to "小米运动类型码",
    "hrZoneWarmUp" to "热身心率区", "hrZoneFatBurn" to "燃脂心率区", "hrZoneAerobic" to "有氧心率区",
    "hrZoneAnaerobic" to "无氧心率区", "hrZoneExtreme" to "极限心率区", "hrZoneEasy" to "轻松心率区",
    "hrZoneThreshold" to "阈值心率区", "hrZoneMaximum" to "最大心率区",
    "ascentSeconds" to "爬升用时", "descentMeters" to "下降", "descentSeconds" to "下降用时",
    "ascentDistance" to "爬升距离", "descentDistance" to "下降距离", "flatDistance" to "平路距离",
    "flatSeconds" to "平路用时", "elevationGain" to "海拔上升", "elevationLoss" to "海拔下降",
    "maxAltitude" to "最高海拔", "minAltitude" to "最低海拔", "averageAltitude" to "平均海拔",
    "stepLengthAvg" to "平均步幅", "averageStride" to "平均步幅", "maxCadence" to "最高踏频",
    "averageCadence" to "平均踏频", "poolLength" to "泳池长度", "swimStyle" to "泳姿",
    "swolfIndex" to "SWOLF 指数", "swolfAvg" to "平均 SWOLF", "swolfMax" to "最大 SWOLF", "swolfMin" to "最小 SWOLF",
    "avgStrokeRate" to "平均划频", "maxStrokeRate" to "最高划频", "minStrokeRate" to "最低划频",
    "averageStrokeDistance" to "平均划距", "totalJumps" to "总次数", "avgJumpRate" to "平均频率", "maxJumpRate" to "最高频率",
    "avg_temperature" to "平均体温", "min_temperature" to "最低体温", "max_temperature" to "最高体温",
    "average_respiration_rate" to "平均呼吸率", "max_respiration_rate" to "最高呼吸率", "min_respiration_rate" to "最低呼吸率",
    "menuitem_spo2" to "血氧", "menuitem_stress" to "压力", "restingCalories" to "静息热量",
    "workout_active_score" to "运动得分", "averageLapPace" to "平均每圈配速",
    "maxPace" to "最大配速值", "minPace" to "最小配速值",
    "startTime" to "开始", "endTime" to "结束",
)

/** 摘要里单位的写法换成中文；没列到的照原样输出。 */
internal val WORKOUT_UNITS: Map<String, String> = mapOf(
    "bpm" to "次/分", "breaths_per_min" to "次/分", "calories_unit" to "千卡", "unit_kcal_per_day" to "千卡/天",
    "meters" to "米", "km" to "公里", "yard" to "码", "ft" to "英尺", "mi" to "英里", "nautical_miles" to "海里",
    "cm" to "厘米", "unit_millimeter" to "毫米", "unit_inch" to "英寸",
    "seconds" to "秒", "minutes_unit" to "分", "milliseconds_ms" to "毫秒", "unit_hours" to "小时",
    "unit_percentage" to "%", "unit_ml_kg_min" to "毫升/千克/分", "unit_ml" to "毫升", "unit_liter" to "升",
    "laps_unit" to "圈", "steps_unit" to "步", "spm" to "步/分", "jumps_unit" to "次", "unit_repetitions" to "次",
    "strokes_unit" to "划", "strokes_minute" to "划/分", "strokes_second" to "划/秒", "strokes_per_length" to "划/趟",
    "jumps_minute" to "次/分", "unit_repetitions_per_minute" to "次/分", "unit_revolutions" to "转",
    "unit_revolutions_per_minute" to "转/分", "unit_rpm" to "转/分",
    "unit_kg" to "千克", "unit_lb" to "磅", "unit_watt" to "瓦", "unit_joule" to "焦", "kilojoule" to "千焦",
    "unit_celsius" to "摄氏度", "unit_fahrenheit" to "华氏度", "degrees" to "度", "knots" to "节",
    "unit_bar" to "巴", "unit_bar_per_minute" to "巴/分", "unit_volt" to "伏", "unit_ampere" to "安",
    "unit_ampere_hour" to "安时", "unit_kg_per_m3" to "千克/立方米",
)
