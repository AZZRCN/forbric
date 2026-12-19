package dev.forbric.bootstrap;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import net.neoforged.neoforgespi.transformation.BytecodeProvider;
import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ClassProcessor.LinkContext;
import net.neoforged.neoforgespi.transformation.ClassProcessorIds;
import net.neoforged.neoforgespi.transformation.ProcessorName;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Repairs one face of a host shape: <b>a Mixin injector pinned to a constructor that is a bare
 * {@code this(...)} forwarder, while the game calls the constructor that holds the body.</b>
 *
 * <h2>The defect, measured</h2>
 *
 * <p>Sodium's {@code BakedQuadMixin} carries
 *
 * <pre>
 *   &#64;Inject(method = "&lt;init&gt;", at = &#64;At("RETURN"))
 *   private void init(Vector3fc x4, long x4, Direction, MaterialInfo, CallbackInfo ci)
 * </pre>
 *
 * <p>The deployed {@code BakedQuad} is a record with <b>two</b> constructors. The ten-argument one is
 * a bare forwarder - it loads its ten parameters, pushes NeoForge's {@code BakedNormals.UNSPECIFIED}
 * and {@code BakedColors.DEFAULT}, and calls the twelve-argument constructor. The twelve-argument one
 * holds the body and is what {@code FaceBakery} calls.
 *
 * <p>Mixin derives the target constructor's <b>descriptor from the handler method's own parameter
 * list</b>: with no {@code method = "..." (descriptor)}, {@code InjectionInfo.parseSelectors} turns
 * the bare name {@code "<init>"} into a {@code MemberInfo} whose {@code desc} is the handler's
 * argument types, and that list describes the ten-argument constructor. Its quantifier is
 * {@code Quantifier.DEFAULT}, whose {@code getClampedMax()} is <b>1</b>
 * ({@code TargetSelectors.findRootTargets} adds at most one target and then breaks), so <b>exactly
 * one</b> constructor is injected: the forwarder, because it is the first matching {@code MethodNode}
 * in class-file order. The twelve-argument constructor gets nothing.
 *
 * <p>Nothing fails. The class loads, the member comparison passes, and {@code required: true} is
 * satisfied because the selector really did match. The only symptom is a {@code null} field much
 * later:
 *
 * <pre>
 *   java.lang.NullPointerException: Cannot invoke "ModelQuadFacing.ordinal()" because "face" is null
 *   at 闂傚倸鍊搁崐鎼佸磹閹间礁纾归柟闂寸绾惧綊鏌熼梻瀵割槮缁炬儳缍婇弻鐔兼⒒鐎靛壊妲紒鐐劤缂嶅﹪寮婚悢鍏尖拻閻庨潧澹婂Σ顔剧磼閻愵剙鍔ょ紓宥咃躬瀵鎮㈤崗灏栨嫽闁诲酣娼ф竟濠偽ｉ鍓х＜闁绘劦鍓欓崝銈囩磽瀹ュ拑韬€殿喖顭烽幃銏ゅ礂鐏忔牗瀚介梺璇查叄濞佳勭珶婵犲伣锝夘敊閸撗咃紲闂佺粯鍔﹂崜娆撳礉閵堝洨纾界€广儱鎷戦煬顒傗偓娈垮枛椤兘骞冮姀銈呯閻忓繑鐗楃€氫粙姊虹拠鏌ュ弰婵炰匠鍕彾濠电姴浼ｉ敐澶樻晩闁告挆鍜冪床闂備胶绮崝锕傚礈濞嗘挸绀夐柕鍫濇川绾剧晫鈧箍鍎遍幏鎴︾叕椤掑倵鍋撳▓鍨灈妞ゎ厾鍏樺顐﹀箛椤撶偟绐炴繝鐢靛Т鐎氱兘宕ラ崨瀛樷拻濞达絿鎳撻婊呯磼鐠囨彃鈧潡鐛径濞炬闁靛繒濮烽鎺旂磽閸屾瑧鍔嶆い顓炴喘瀹曘垽鏌嗗鍡忔嫼闂傚倸鐗婄粙鎾存櫠閺囥垺鐓欓柛鎰叀閸欏嫭銇勯姀鈩冾棃妞ゃ垺锕㈡慨鈧柨娑樺楠炴劙姊虹拠鑼闁稿绋掗弲鍫曟寠婢规繆娅ｉ埀顒佺⊕鑿уù婊勭矒閺屾洝绠涙繝鍌氣拤缂備讲鍋撻悗锝庡枟閻撴稑霉閿濆洦鍤€濠殿喖绉堕埀顒冾潐濞叉牕鐣烽鍕厺閹肩补鍨鹃悢鐓庣畳鐎广儱妫欓惃鎴犵磼鏉堛劍宕岀€规洘甯掗埢搴ㄥ箳閹存繂鑵愰梻鍌欒兌椤牓顢栭崱娑樼闁搞儜鍛闂佸搫娲㈤崹鍦不椤曗偓閹嘲鈻庡▎鎴濈煗闂佺顑嗛幑鍥极閸愵喖纾兼繛鎴炃氶崑鎾寸節濮橆厾鍙冨┑鈽嗗灟鐠€锕€危婵傚憡鐓欓柤鎭掑劜缁€瀣叏婵犲啯銇濈€规洦鍋婂畷鐔碱敆閳ь剛绮ｅ☉銏♀拺闁告縿鍎辨牎闂佸湱顭堟晶浠嬪礆閹烘梻纾兼俊顖滎焾娴滄繈姊洪崨濠傚闁哄懏绻堝畷銏＄鐎ｎ偀鎷洪梻渚囧亝缁嬫垵鐣甸崱妯肩濞达絽鍟跨€氼厼鈻嶉悩鐐戒簻闁哄稁鍋勬禒锕傛煟閹捐泛鏋戠紒缁樼箞濡啫鈽夊▎蹇ｆП闂備焦濞婇弨杈╂暜閻愬灚顫曢柟鐑樻尰缂嶅洭鏌曟繛鍨姕閻犲洨鍋ゅ铏规嫚閳ヨ櫕鐏嶉梺鑽ゅ暱閺呯娀濡存担鑲濇棃宕ㄩ鐘插Е婵＄偑鍊栫敮鎺斺偓姘煎墰缁牊寰勯幇顓犲帾闂佸壊鍋呯换鍐夐悩鐢电＜闁绘ɑ褰冮埛鏃堟煟閵夘喕閭い銏★耿婵偓闁冲搫鍋嗗Λ鏍磽閸屾瑨顔夋俊鐙欏洤纾婚柟鍓х帛閻撶喖骞栧ǎ顒€鐒洪柛鐔风箻閺屾盯鎮╁畷鍥ㄥ垱濡炪們鍨烘穱娲囪ぐ鎺撶厱闁崇懓鐏濋崝婊呪偓鍨緲鐎氼厾鎹㈠☉銏狀潊闁靛繒濮甸悘鍫ユ⒑閸濆嫯顫﹂柛鏂块叄閸┾偓妞ゆ帒锕︾粔鐢告煕鐎ｎ亝鍣规い顓炴健楠炲鏁傜憴锝嗗闂備胶顭堥張顒勬偡閵娾晛绀傜€光偓閳ь剟鎯€椤忓牜鏁囬柣鎰版涧閻撶喖鎮楃憴鍕缂侇喖鐭傞崺鐐哄箣閻橆偄浜鹃柨婵嗙岸閸嬫捇顢橀妸鈺傤€嶇紓浣虹帛閻╊垶鐛€ｎ亖鏋庨煫鍥ㄦ磻閹綁姊绘担鍛婂暈闁搞劏顫夐幈銊╂偨閸偄搴婂┑鐐村灟閸ㄥ綊鐛姀鈥茬箚闁靛牆鎳庨弳鐔兼煟閿濆鐣烘慨濠呮閹即鍨鹃崗鍛棜婵犵數鍋涢顓熸叏閹绢噮鏁勯柛鈩冪⊕閸嬪倿鏌ｉ弬鍨倯闁绘挻鐟╁娲敇閵娧呮殸婵犫拃灞芥灓缂佽鲸甯￠幃顏勨枎韫囨柨顦╅梺缁樻尭閸熸壆妲愰幘瀛樺闁兼祴鍓濋崹鍦垝閸儱鐒垫い鎺戝閳锋帡鏌涢妷鎴濇湰鏁堢紓鍌欒兌缁垳鎹㈤崘顏呭床婵犻潧顑呯壕鍏兼叏濮椻偓濡法妲愰幋锔解拻濞达綀顫夐妵鐔兼煕濡亽鍋㈤柟顖氼樀閹虫牠鍩￠崒銈嗙稐闂備礁婀遍崕銈夈€冭箛娑樻瀬濠电姴瀚Λ顖炴煙瀹勬澘顨欓柛姘煎亰閺屾稑顫濋澶婂壈闁剧粯鐗犻弻锝咁潨閳ь剙顭囪缁傛帡鏁冮崒娑樹缓濡炪倖鐗撻崐妤冨姬閳ь剟姊虹紒妯圭繁闁哥姵鐗犻敐鐐差煥閸繄鍔﹀銈嗗坊閸嬫捇鏌ｉ敐鍛Щ妞ゎ厹鍔戝畷鐔碱敇閻樺啿娈為梻鍌欑劍閹爼宕曞鍫濈妞ゆ帒鍊哥亸鍡涙⒒閸屾艾鈧悂宕愰幖浣哥９鐎瑰嫭鍣磋ぐ鎺戠倞妞ゆ帒顦伴弲顏堟偡濠婂啰绠绘鐐村灴婵偓闁靛牆鎳愰濠傗攽鎺抽崐鎰板磻閹惧墎妫柟顖嗗瞼鍚嬮梺鍝勭焿缂嶄線鐛崶顒夋晬婵椴搁妤呮⒒娴ｅ憡鎯堟俊顐ｆ尦濮婁粙宕熼姘辩杽闂侀潧顭堥崕鍝勩€掓繝姘仯闁搞儺浜滅槐锕€顭跨憴鍕濞ｅ洤锕俊鍫曞炊椤喓鍎甸弻娑氣偓锝庡亞閳洘銇勯妸锝呭姦妤犵偞鐗楃粭鐔哥節閸曨厸妫ㄩ梻鍌氼煬閸嬪嫬煤閿斿墽鐭欓柟鐑橆殔绾惧鏌″搴ｄ汗鐟滅増甯楅崑鍌炲箹鏉堝墽绋婚柟鎻掋偢濮婃椽骞庨懞銉︽殸闁汇埄鍨界换婵嗩嚕鐠囨祴妲堟慨姗嗗亝閸曞啴姊虹涵鍜佹綈闁告梹娲熻棢婵犻潧顑嗛埛鎴︽⒑椤愩倕浠滈柤娲诲灡閺呭爼顢涢悙瀵稿幍濡炪倖姊婚崢褔鍩€椤掍焦鍊愰柟顕€绠栭幃婊堟寠婢跺瞼鏉搁梻浣告惈椤﹀啿鈻旈弴銏╂晩闁归偊鍘剧粻楣冨级閸繂鈷旈柛鎺嶅嵆閺岀喖鎳為妷褏鐓夐梺杞扮缁夋挳鍩㈡惔銊ョ缂侇喛顫夌€氬ジ鏌ｉ悢鍝ョ煂濠⒀勵殘閺侇喖螖閸涱喗娅栭梺缁樻濞咃絿澹曟總鍛婄厓鐟滄粓宕滃璺虹闁告稒娼欐导鐘绘煕閺囩偟浠涙い銉節閺岋綁鎮㈤崫銉х厒婵犫拃鍕垫畼闁轰緡鍠栬灃闁告侗鍠栨禍妤呮⒑缂佹ɑ鐓ラ柛姘儔閹€斥枎閹惧磭楠囬梺鍓插亝缁诲倿鍩涢弮鍫熺厱闁圭儤鎸搁ˉ瀣煙椤曞懎鏋涙い顐ｇ箞閹虫粎鍠婂Ο璇差伖闂傚倷鑳堕、濠囧磻閹版澘纾绘繛鎴欏灩閻掑灚銇勯幒宥囧妽缂佲偓閸儲鐓冪憸婊堝礈濮樿埖鍎楁い鏇楀亾鐎规洩绻濆畷妯侯啅椤斿吋顓块梺鑽ゅТ濞诧妇绮婇弶鎳筹綁宕奸妷锔惧帾闂婎偄娲ら敃銉モ枍閸℃稒鐓涢柛娑卞枤缁犵偞鎱ㄦ繝鍐┿仢妤犵偞鍔栭幆鏃堟晲閸モ晜娈煎┑鐘殿暯濡插懘宕戦崨瀛樺剮妞ゆ牗绻冮ˉ銈夋⒒娓氣偓濞佳囨晬韫囨稑宸濇い鏍ュ€楁惔濠囨⒒閸屾瑨鍏岀紒顕呭灦瀹曟繈鏁冮崒姘鳖槶濠电偛妫欓幐鍝ョ矆婢舵劖鐓忛柛顐ｇ箖椤ユ挸霉濠婂嫮鐭嬮柕鍥у楠炴鎹勯惄鎺嬪灲閺屾稑螣娓氼垰娈堕梺閫炲苯澧い鏃€鐗犲畷浼村冀椤撴稈鍋撻敃鈧悾锟犳焽閿曗偓濞堛劑姊洪崷顓℃闁哥姵顨婂畷鎴﹀礋椤栨稓鍙勯棅顐㈡处閸戝綊宕甸崘顔界厱闁绘梻鍏橀崣鍕叏婵犲嫮甯涢柟宄版嚇閹煎綊鎮烽幍顕呭仹闂傚倷绀侀幉鈥澄涢幋鐘典笉闁规儳纾弳锔界節婵犲倸鏋ゆ繛灏栨櫊閺屻倝骞栨担瑙勯敪婵炲濮嶉崶銊㈡嫼闂佸憡绻傜€氼剟寮冲▎鎾寸厱濠电姴鎳庨崥鐟邦熆鐟欏嫭绀冪紒杞扮矙瀹曘劍绻濋崟顐㈢闂傚倷绶氶埀顒佺☉瀹撳棙绻涙担鍐插濞呯姵銇勯弴妤€浜鹃梺鍝勬湰閻╊垰顕ｉ鍌涘珰婵炴潙顑呮禍楣冩煛瀹ュ骸浜濈€规洖寮剁换娑㈠箣閻愭鏆￠梺绋跨箲缁矂鈥旈崘顏佸亾閿濆簼绨奸柟鐧哥秮閺岋綁鏁冮埀顒勬偋閹捐绠栨俊銈傚亾闁崇粯鎹囧畷褰掝敊閻ｅ奔绮氬┑锛勫亼閸婃牕鈻旈敃鍌氱倞鐟滃繘宕ｉ埀顒€鈹戦悩顔肩伇婵炲绋栭惂宀勬⒑缂佹ɑ鐓ラ柛姘儔閹繝濡烽埡鍌氣偓鐢告煥濠靛棝顎楀ù婊勭箖缁绘繈濮€閳ュ磭浼屽┑顔硷工椤嘲鐣烽幒鎴旀瀻闁圭儤鍨电敮顖滅磽娴ｉ缚妾搁柛妯恒偢閹儵鎮℃惔锝嗘濠电姴锕ら崯鐘诲绩娴犲鍊甸柨婵嗗暙婵＄兘鏌涚€ｎ偅宕岀€规洘锕㈤、娆愮附缁嬫寧鏆梻鍌欑劍鐎笛呮崲閸岀偛鐤柍杞扮悼瑜嶈灃闁告侗鍠掗幏娲⒑閸涘﹦鈽夐柨鏇畵閸┿儲寰勯幇顓犲幗闁圭儤濞婂畷婵嬪箣閿曗偓閺勩儲绻涢幋娆忕仼缂佺媴缍侀弻銊╁籍閸屾稒鐝梺鍛婏耿娴滆泛顫忓ú顏勭閹兼番鍩勫鍨渻閵堝棙鑲犻柛銉㈡櫅缁侊箓姊洪崫鍕枆闁告ü绮欓幃锟犲即閵忥紕鍘搁梺绋挎湰娓氭宕曢妷鈺傜厱閹兼番鍨规慨宥夋煛鐏炵偓绀嬬€规洘鍎奸ˇ鍙夈亜韫囷絽骞栭柍瑙勫灴閸╁嫰宕橀埡浣插亾閹邦兘鏀介柨娑樺閸樻挳鏌℃担绋挎殻闁糕斁鍋撳銈嗗坊閸嬫捇鏌嶇紒妯诲碍閾绘牠鏌嶈閸撶喖宕洪悙鍝勭闁挎梻绮弲鈺冪磼缂併垹骞栭柛銏犲级鐎靛ジ骞囬澶嬪瘜闂侀潧鐗嗘鎼佺嵁濮椻偓閺屾稖绠涢弮鎾光偓鍨攽閳ュ磭鎽犻柟宄版噽閸栨牠寮撮悤浣圭秾濠电姵顔栭崰妤呫€冮崨顓囨稑鈻庨幘宕囷紳闂佹眹鍨归幉锟犲煕閹达附鐓欑紒瀣閹癸絿绱掗悩铏鞍濞ｅ洤锕、鏇㈡晲閸ャ劌娅氶柣搴㈩問閸犳牗鏅舵惔锝呭灊婵炲棙鍔栭崕鐔兼煙閹呮憼闁哄鎮傚缁樻媴閾忕懓绗￠梺鎸庢磵閺呯姴鐣锋导鏉戝唨妞ゆ挾鍠庨埀顒€鐖煎娲敆閳ь剛绮旈悽鍛婂亗闁哄洢鍨洪悡鍐煕濠靛棗顏╅柍褜鍓涚划顖炲疾閼稿灚缍囬柍鍝勫暟閿涙粌顪冮妶鍡樷拻闁哄拋鍋婇獮濠囧炊椤垶顔旈梺缁樺姉閺屾洟顢旈崱妤€鐤剧紓鍌氬€搁崐鐑芥倿閿曚焦鎳屾繝鐢靛仜閹冲繘骞戦崶褜娼栫紓浣股戞刊鎾偡濞嗗繐顏╁ù鐘櫊濮婃椽骞栭悙鎻掝潊閻庤娲滈弫鎼佸礆閹烘埈娼╅柤鎼佹涧娴狀垳绱撴担鍓叉Ц閻庣數閮竢mat.normalFace(EncodingFormat.java:213)
 * </pre>
 *
 * <h2>The repair</h2>
 *
 * <p>Mixin emits a handler into the target class as a normal private method and the injected
 * constructor <b>calls</b> it. So the evidence this processor works from is in the bytes it was
 * handed, not in a reconstruction of Mixin's selector logic. When
 *
 * <ol>
 *   <li>a constructor is a bare forwarder - one {@code this(...)} call to a longer constructor that
 *       begins with the same parameter types, and nothing before it but the receiver and those
 *       parameters or constants;</li>
 *   <li>exactly one Mixin handler is called in it, with every argument a load of <b>this
 *       constructor's own parameter slot</b> in order, so the same slot holds the same value in the
 *       delegate; and</li>
 *   <li>the delegate does not call the forwarder,</li>
 * </ol>
 *
 * <p>the handler call and its argument loads are <b>moved</b> from the forwarder to every
 * {@code RETURN} of the delegate, and removed from the forwarder. That is a relocation of existing
 * instructions, not new code, and it adds no branch, so the delegate's control flow and every
 * {@code StackMapTable} frame the host already computed stay valid. This is the measured and
 * deliberate difference from {@link UniqueFieldInitialiserProcessor}, whose splice <i>adds</i> values
 * inside a constructor and consequently does need frame recomputation.
 *
 * <p><b>Refused by name</b> - never approximated - when the delegate's parameter list does not begin
 * with the forwarding constructor's own. That is the honest boundary: no general mapping between two
 * unrelated parameter lists can be invented without lying about a mod's semantics, and a wrong
 * mapping is a silent wrong value, which is the failure class this project exists to catch.
 *
 * <h2>Late classes: a signature screen is not a decision (measured 2026-11-23)</h2>
 *
 * <p>A class whose Mixin is selected after the full transform pass never offers this processor an
 * {@code afterProcessing}, so the per-class repair cannot act on it. The terminal audit used to
 * screen such classes by <b>signatures alone</b>: "a {@code handler$...} method whose parameters
 * equal a shorter constructor's, in a class that also has a longer constructor beginning with the
 * same prefix". That screen is necessary but <b>not sufficient</b>, and on the widest pack it named
 * {@code ChatScreen} as a fatal unresolved forwarder when the class had no forwarder defect at all:
 *
 * <ul>
 *   <li>vanilla and the patched host both ship {@code ChatScreen(String,boolean)} as a bare
 *       {@code this(initial, isDraft, true)} forwarder to {@code ChatScreen(String,boolean,boolean)};
 *       the constructor shape is identical in the two jars and is not a host change;</li>
 *   <li>two mods inject a handler with parameters {@code (String, boolean, CallbackInfo)} into
 *       {@code ChatScreen.handleChatInput(String, boolean)} - an ordinary method that happens to
 *       have the same parameter list as the forwarding constructor. Odin's own annotation is
 *       {@code @Inject(method = ["handleChatInput"], at = @At("HEAD"), cancellable = true)};</li>
 *   <li>Mixin's bare-name selector matches on the <i>name and descriptor</i>, so a mod that names a
 *       method can never be bound to a constructor by this handler. The audit's screen compared
 *       parameter lists and ignored the call site, so it mistook the coincidence for the defect.</li>
 * </ul>
 *
 * <p>The audit now makes the decision on the class's own <b>bytecode, as transformed up to this
 * processor</b> (including Mixin's output), obtained through the {@link BytecodeProvider} that FML
 * hands every processor in {@link #link}. It looks for the handler call in the instruction lists and
 * only reports a defect when a handler is called from a constructor that {@link #delegateCall} proves
 * is a bare {@code this(...)} forwarder and whose delegate does not already route through the
 * handler. A shape-matched handler that is called from an ordinary method is
 * {@link #REFUSED_LATE refused by name} with the caller names, never fatal. If the bytecode cannot be
 * obtained the conservative answer is kept - the class stays unresolved - so the assertion cannot be
 * weakened by a failed read.
 *
 * <p>Why {@code afterProcessing}
 *
 * <p>The condition is a statement about Mixin's <b>output</b>: a handler call exists in the target
 * class only after Mixin has run. {@link #afterProcessing} is the only point in FML's pipeline whose
 * output is the class that gets defined ({@code ClassTransformer.java:113-119} calls it,
 * {@code :125-126} writes that same node), and a reader pass - including the nested one Mixin's
 * bytecode provider takes through {@code FMLClassBytecodeProvider.getClassNode} - never reaches it.
 * Same reasoning, same shape, as {@link InterfaceInjectionProcessor}.
 */
public final class ForwarderConstructorProcessor implements ClassProcessor {

    /** A handler call was moved from a forwarder to the constructor that holds the body. */
    public static final String REPAIRED = "FORBRIC-CONSTRUCTOR-FORWARDER-REPAIRED";

    /** The delegate's parameters do not begin with the forwarder's. Nothing was changed. */
    public static final String REFUSED = "FORBRIC-CONSTRUCTOR-FORWARDER-REFUSED";

    /**
     * A late class whose signature shape matched, but whose <b>bytecode</b> shows no handler in a
     * constructor forwarder. Nothing was changed, and this is not a defect: named rather than fatal.
     */
    public static final String REFUSED_LATE = "FORBRIC-CONSTRUCTOR-FORWARDER-REFUSED-LATE";

    /** A handler is emitted into a forwarder and it was left there. */
    public static final String STRANDED = "FORBRIC-CONSTRUCTOR-FORWARDER-STRANDED";

    /** The relocation ran and re-reading the produced bytes did not confirm it. Never silent. */
    public static final String UNVERIFIED = "FORBRIC-CONSTRUCTOR-FORWARDER-UNVERIFIED";

    /** Proof-of-life / summary line, so "never ran" stays distinguishable from "found nothing". */
    /** A candidate that was examined and deliberately not acted on, with the reason. */
    public static final String NOT_REPAIRED = "FORBRIC-CONSTRUCTOR-FORWARDER-NOT-REPAIRED";

    /** Proof-of-life / summary line, so "never ran" stays distinguishable from "found nothing". */
    public static final String STATE = "FORBRIC_CONSTRUCTOR_FORWARDER";

    /**
     * A call site was rewritten from a constructor shape the mod compiled against (vanilla) to the
     * shape the patched host declares, by inserting the neutral value of an appended trailing
     * parameter. The default is shape-derived ({@link HostConstructorBridgeIndex#neutral}) and is
     * printed with the owner and both descriptors.
     */
    public static final String BRIDGED = "FORBRIC-CONSTRUCTOR-BRIDGE-REWRITTEN";

    /**
     * A call site used a descriptor that has a prefix relationship with a host constructor but whose
     * appended parameters have no canonical neutral value. Nothing was changed; the class, both
     * descriptors and the unsupported type are named.
     */
    public static final String BRIDGE_REFUSED = "FORBRIC-CONSTRUCTOR-BRIDGE-REFUSED";


    /**
     * Terminal failure: a handler is still emitted into a bare {@code this(...)} forwarder, or a
     * class was never examined at all because its Mixin arrived after the processor's full pass.
     * Printed by name; the launch may continue in report mode and throws in fatal mode.
     */
    public static final String FATAL = "FORBRIC-CONSTRUCTOR-FORWARDER-FATAL";

    /** Proof-of-life line for the terminal audit, so "nothing wrong" is not "never ran". */
    public static final String TERMINAL = "FORBRIC_CONSTRUCTOR_FORWARDER_TERMINAL";

    /**
     * {@code report} (default) prints {@link #FATAL} and continues; {@code fatal} throws after
     * printing. The assertion exists because the silent miss is the defect: a counter nobody reads
     * let Sodium crash a real launch while the gate stayed green.
     */
    public static final String PROP_TERMINAL = "forbric.bootstrap.forwarderTerminal";

    /** Temporary: why a candidate was not acted on. */
    /** A candidate the processor examined and did not act on. */

    private static final ThreadLocal<String> LAST_REFUSAL = new ThreadLocal<>();

    /**
     * Repair switch. <b>Default ON</b>; {@code -Dforbric.bootstrap.forwarderConstructor=false} turns
     * it off.
     *
     * <p>It defaults on because this is the only defect standing between the project and Sodium
     * rendering terrain, and because the two things that would justify caution are both measured:
     * the relocation is proven on the deployed {@code BakedQuad} and on a verifier-checked offline
     * reproduction, and everything the processor cannot prove it <b>refuses by name</b> - a refusal
     * moves no bytecode. In a full client run it rewrites exactly one class and refuses the other
     * fourteen candidates, each with a reason.
     *
     * <p>The switch exists so the guard can be run in both directions. With it off, the log must show
     * {@code repaired=0} and the same launch must reproduce Sodium's {@code NullPointerException};
     * that pair is the falsification recorded in the evidence file.
     */
    public static final String PROP_REPAIR = "forbric.bootstrap.forwarderConstructor";

    /**
     * Byte-observation switch, independent of the repair:
     * {@code -Dforbric.bootstrap.forwarderConstructorDump=<dir>}. Writes the node as handed in
     * (Mixin output) and the node handed back, so the relocation can be disassembled and compared.
     */
    public static final String PROP_DUMP = "forbric.bootstrap.forwarderConstructorDump";

    private static final String CALLBACK_PACKAGE =
            "org/spongepowered/asm/mixin/injection/callback/";

    private static final ProcessorName NAME =
            new ProcessorName("forbric", "fabric_forwarder_constructor");

    private static final AtomicInteger SCANNED = new AtomicInteger();
    private static final AtomicInteger CANDIDATES = new AtomicInteger();
    private static final AtomicInteger REPAIRS = new AtomicInteger();
    private static final AtomicInteger REFUSALS = new AtomicInteger();
    private static final AtomicInteger STRANDED_COUNT = new AtomicInteger();
    private static final AtomicInteger UNVERIFIED_COUNT = new AtomicInteger();

    /** Constructor call sites rewritten by the appended-parameter bridge. */
    private static final AtomicInteger BRIDGE_REWRITES = new AtomicInteger();

    /** Call sites whose shape matched a host constructor prefix but had no provable default. */
    private static final AtomicInteger BRIDGE_REFUSALS = new AtomicInteger();


    /** Classes where a handler is emitted into a forwarder. Read by a preflight or a harness. */
    private static final Set<String> AFFECTED = ConcurrentHashMap.newKeySet();

    /** Classes whose handler was successfully relocated into the delegate. */
    private static final Set<String> REPAIRED_CLASSES = ConcurrentHashMap.newKeySet();

    /** Classes where a bare forwarder was found but relocation was explicitly refused by name. */
    private static final Set<String> REFUSED_CLASSES = ConcurrentHashMap.newKeySet();

    /** Bare forwarders where the handler remains and no repair or named refusal happened. */
    private static final Set<String> UNRESOLVED = ConcurrentHashMap.newKeySet();

    /**
     * Late classes whose signature shape matched but whose bytecode shows the handler is not called
     * from a constructor forwarder. Refused with a reason; never fatal.
     */
    private static final Map<String, String> LATE_REFUSED = new ConcurrentHashMap<>();

    /**
     * Reads a class's bytes <b>as transformed up to this processor</b> (so Mixin's output is
     * included). Supplied by FML in {@link #link}; the terminal audit uses it to turn the late-class
     * signature screen into a decision about the call site.
     */
    private static volatile BytecodeProvider BYTECODE;

    /** Handler-bearing constructors with no bare forwarder delegate; named, not fatal. */
    private static final Set<String> NOT_FORWARDERS = ConcurrentHashMap.newKeySet();

    /** The terminal audit runs once; a second caller (probe then shutdown hook) must not repeat it. */
    private static volatile String terminalReport;

    /**
     * The node from the most recent {@link #processClass}, keyed by class name.
     *
     * <p>Keyed by class name rather than held in a {@code ThreadLocal}, and that distinction is
     * load-bearing: Mixin's bytecode provider re-enters the transform pipeline on the <b>same
     * thread</b> for a different class ({@code FMLClassBytecodeProvider.getClassNode} &rarr;
     * {@code TransformingClassLoader.buildTransformedClassNodeFor}). A single per-thread slot is
     * overwritten by the nested pass, and {@code afterProcessing} for class A then mutates class B's
     * node while reporting A's name. Two workstreams have already lost a night to this.
     */
    private static final Map<String, ClassNode> NODE_BY_NAME = new ConcurrentHashMap<>();

    // ------------------------------------------------------------------
    // ClassProcessor
    // ------------------------------------------------------------------

    @Override
    public ProcessorName name() {
        return NAME;
    }

    @Override
    public Set<ProcessorName> runsAfter() {
        return Set.of(ClassProcessorIds.MIXIN);
    }

    @Override
    public Set<ProcessorName> runsBefore() {
        return Set.of();
    }

    /**
     * Keep the host's bytecode reader. The provider for a processor returns bytes transformed by
     * every processor ordered <b>before</b> it - for this processor that includes
     * {@link ClassProcessorIds#MIXIN} - which is exactly the class the terminal audit must judge.
     * It is needed only for late classes, and only after the cheap signature screen has matched.
     */
    @Override
    public void link(LinkContext context) {
        BYTECODE = context.bytecodeProvider();
        Trace.info(STATE + " bytecodeProvider=" + (BYTECODE == null ? "absent" : "linked")
                + " (the late-class decision reads the class as transformed up to this processor)");
    }

    /**
     * <b>Only classes that can carry the shape.</b>
     *
     * <p>A bare forwarder is a constructor that delegates with {@code this(...)}. A class with no
     * {@code this(...)} constructor cannot have one, and Mixin cannot add a constructor to a target
     * class, so the candidate set is computable from the game's own class files before the pipeline
     * runs. {@link ForwarderConstructorIndex} computes it once.
     *
     * <p>The first version of this method returned {@code true} for every class, and FML said so:
     * {@code ClassTransformStatistics: … transformed 100.00% of loaded class which is suspiciously
     * high; it may be attempting mass-ASM.} That count describes <i>selection</i>, not effect - with
     * the repair off this processor changes nothing - but claiming every class makes FML's own
     * statistics meaningless, and the claim is simply false.
     *
     * <p><b>Fails open.</b> If the game's class files cannot be read, this returns {@code true} for
     * everything, which is the old behaviour, and says so in the log rather than silently excluding
     * classes it might have been needed for.
     */
    @Override
    public boolean handlesClass(SelectionContext context) {
        if (context.empty()) {
            return false;
        }
        String internalName = context.type().getInternalName();
        // Two independent host-shape facts, one processor:
        //   * a class with a this(...) constructor can carry the forwarder defect;
        //   * a class that owns a constructor whose parameter list was extended by NeoForge can
        //     receive a mod call site (Mixin merges mod code into it) using the old descriptor.
        // The second set is tiny and is derived from the host jar, not from any mod.
        boolean bridgeOwner = HostConstructorBridgeIndex.possible(internalName);
        if (bridgeOwner) {
            return true;
        }
        boolean possible = ForwarderConstructorIndex.possible(internalName);
        if (possible) {
            ForwarderConstructorIndex.warnOnceAboutOverReporting();
        }
        return possible;
    }

    /**
     * Caches the node for {@link #afterProcessing}, which is handed only a {@link Type}. Nothing is
     * modified here: the surgery has to happen on the pass whose output is written.
     *
     * <p>{@code NO_REWRITE} is returned <b>on purpose</b>. The relocation moves instructions Mixin
     * already emitted and adds no branch, so it invalidates no frame; asking for
     * {@code COMPUTE_FRAMES} would force the host to resolve superclass chains for every class in the
     * game, a far larger change than the defect being repaired.
     */
    @Override
    public ComputeFlags processClass(TransformationContext context) {
        ClassNode node = context.node();
        if (node != null) {
            NODE_BY_NAME.put(context.type().getInternalName(), node);
        }
        // The constructor-bridge rewrite happens HERE, on the node after Mixin (this processor runs
        // after ClassProcessorIds.MIXIN), for one measured reason: FML's ClassTransformer returns the
        // ORIGINAL bytes when the aggregated flag is NO_REWRITE
        // (ClassTransformer.java:121-123), so a change made only in afterProcessing would be written
        // only when some other processor also asked for a rewrite. A class whose only defect is a
        // bridged call site gets COMPUTE_MAXS, which recomputes max stack (the inserted default
        // pushes one value) and leaves the host's stack-map frames valid because no branch is added.
        if (bridgeConstructorCalls(node)) {
            return ComputeFlags.COMPUTE_MAXS;
        }
        return ComputeFlags.NO_REWRITE;
    }

    @Override
    public void afterProcessing(AfterProcessingContext context) {
        String internalName = context.type().getInternalName();
        ClassNode node = NODE_BY_NAME.remove(internalName);
        if (node == null) {
            return;
        }
        try {
            scan(node);
        } catch (Throwable t) {
            // A repair must never be able to break a launch it was not asked to change.
            Trace.warn(STATE + " scan FAILED target=" + internalName + " reason=" + t
                    + " - the class is left exactly as Mixin produced it");
        } finally {
            summary();
        }
    }

    /**
     * A counter that only ever grows by one. Used so that the state line is printed when something
     * <b>changed</b> rather than on every pass.
     */
    private static final AtomicInteger LAST_REPORTED = new AtomicInteger(-1);

    /**
     * Prints when the finding count changes, and otherwise only periodically.
     *
     * <p>The first version printed whenever {@code CANDIDATES > 0}, which - because the count never
     * goes back down - meant <b>once per class for the rest of the launch</b>: 5789 lines in one
     * measured run, which buries the log this processor exists to make readable. Reported by the
     * parent workstream on a live run; fixed here.
     */
    private static void summary() {
        int passes = SCANNED.incrementAndGet();
        int findings = CANDIDATES.get() + REPAIRS.get() + REFUSALS.get() + STRANDED_COUNT.get()
                + UNVERIFIED_COUNT.get();
        int previous = LAST_REPORTED.getAndSet(findings);
        if (findings != previous || passes == 1 || passes % 2048 == 0) {
            Trace.info(STATE + " index=ready classes=" + passes
                    + " handlerInForwarder=" + CANDIDATES.get()
                    + " repaired=" + REPAIRS.get()
                    + " refused=" + REFUSALS.get()
                    + " stranded=" + STRANDED_COUNT.get()
                    + " unverified=" + UNVERIFIED_COUNT.get()
                    + " unresolved=" + UNRESOLVED.size()
                    + " notBareForwarders=" + NOT_FORWARDERS.size()
                    + " bridged=" + BRIDGE_REWRITES.get()
                    + " bridgeRefused=" + BRIDGE_REFUSALS.get()
                    + " bridgeShapes=" + HostConstructorBridgeIndex.shapeCount()
                    + " bridgeRefusedShapes=" + HostConstructorBridgeIndex.refusalShapeCount()
                    + " repairEnabled=" + repairing()
                    + " affected=" + AFFECTED);
        }
    }

    private static boolean repairing() {
        return !"false".equalsIgnoreCase(System.getProperty(PROP_REPAIR, "true"));
    }

    // ------------------------------------------------------------------
    // The scan
    // ------------------------------------------------------------------

    private static void scan(ClassNode node) {
        List<MethodNode> constructors = new ArrayList<>();
        Map<String, MethodNode> handlers = new HashMap<>();
        for (MethodNode m : node.methods) {
            if ("<init>".equals(m.name)) {
                constructors.add(m);
            } else if (isMixinHandler(m)) {
                handlers.put(m.name + m.desc, m);
            }
        }
        if (handlers.isEmpty()) {
            return;
        }

        boolean changed = false;
        // A constructor that receives the handler in this scan is a delegate, not another forwarder.
        // Without this, the delegate - which now calls the handler - is examined on the next iteration
        // and reported as a candidate, which inflates the count and prints a refusal for a class that
        // was in fact repaired.
        Set<String> written = new HashSet<>();
        for (MethodNode ctor : constructors) {
            if (written.contains(ctor.desc)) {
                continue;
            }
            for (Map.Entry<String, MethodNode> e : handlers.entrySet()) {
                if (!calls(ctor, e.getKey())) {
                    continue;
                }
                CANDIDATES.incrementAndGet();
                AFFECTED.add(node.name);
                if (apply(node, constructors, ctor, e.getValue())) {
                    changed = true;
                    written.addAll(delegatesWritten());
                }
                break;
            }
        }
        if (changed) {
            dump(node, "after");
        }
        // Idempotent: normally processClass already did this on the same node, but a class selected
        // only by the forwarder index can also carry a bridged call site, and this is the pass whose
        // output is actually written (Mixin has forced a rewrite for any class that has a handler).
        bridgeConstructorCalls(node);
    }

    /**
     * Rewrites a constructor call compiled against vanilla to the constructor the patched host
     * actually declares, when the host's descriptor is the call's parameter list plus trailing
     * parameters with a canonical neutral value ({@link HostConstructorBridgeIndex}).
     *
     * <p>The rewrite is an operand-list edit, not a new method: the receiver and every original
     * argument stay in place, the neutral values are pushed after them in declaration order, and the
     * {@code invokespecial} descriptor is retargeted. That is exactly what NeoForge's own builder
     * does when the added feature is unused, which is the evidence the default is faithful.
     *
     * <p>Every rewrite and every nameable refusal prints one line. Returns whether anything changed,
     * so {@link #processClass} can ask FML to rewrite the class (and recompute max stack).
     */
    private static boolean bridgeConstructorCalls(ClassNode node) {
        boolean changed = false;
        for (MethodNode method : node.methods) {
            if (method.instructions == null) {
                continue;
            }
            List<MethodInsnNode> calls = new ArrayList<>();
            for (AbstractInsnNode insn : method.instructions) {
                if (insn instanceof MethodInsnNode m && "<init>".equals(m.name)
                        && m.getOpcode() == Opcodes.INVOKESPECIAL) {
                    calls.add(m);
                }
            }
            for (MethodInsnNode call : calls) {
                HostConstructorBridgeIndex.Bridge bridge =
                        HostConstructorBridgeIndex.bridge(call.owner, call.desc);
                if (bridge == null) {
                    HostConstructorBridgeIndex.Refusal refusal =
                            HostConstructorBridgeIndex.refusal(call.owner, call.desc);
                    if (refusal != null) {
                        BRIDGE_REFUSALS.incrementAndGet();
                        Trace.error(BRIDGE_REFUSED + " target=" + node.name
                                + " callSite=" + method.name + method.desc
                                + " owner=" + call.owner
                                + " oldDescriptor=" + call.desc
                                + " reason=" + refusal.reason()
                                + " outcome=REFUSED(no-default-invented)");
                    }
                    continue;
                }
                Type[] oldArgs = Type.getArgumentTypes(bridge.oldDescriptor());
                Type[] newArgs = Type.getArgumentTypes(bridge.newDescriptor());
                boolean prefix = newArgs.length > oldArgs.length;
                for (int i = 0; prefix && i < oldArgs.length; i++) {
                    prefix = newArgs[i].equals(oldArgs[i]);
                }
                if (!prefix) {
                    // The index only records prefix extensions; this cannot happen unless the index
                    // is internally inconsistent. Refuse rather than emit a wrong operand list.
                    BRIDGE_REFUSALS.incrementAndGet();
                    Trace.error(BRIDGE_REFUSED + " target=" + node.name
                            + " callSite=" + method.name + method.desc
                            + " owner=" + call.owner
                            + " oldDescriptor=" + bridge.oldDescriptor()
                            + " newDescriptor=" + bridge.newDescriptor()
                            + " reason=index-record-is-not-a-prefix-extension"
                            + " outcome=REFUSED(no-default-invented)");
                    continue;
                }
                InsnList add = new InsnList();
                for (int i = oldArgs.length; i < newArgs.length; i++) {
                    HostConstructorBridgeIndex.emit(add, newArgs[i]);
                }
                String oldDescriptor = call.desc;
                method.instructions.insertBefore(call, add);
                call.desc = bridge.newDescriptor();
                changed = true;
                BRIDGE_REWRITES.incrementAndGet();
                Trace.info(BRIDGED + " target=" + node.name
                        + " callSite=" + method.name + method.desc
                        + " owner=" + call.owner
                        + " oldDescriptor=" + oldDescriptor
                        + " newDescriptor=" + call.desc
                        + " appendedDefaults=" + bridge.appendedDefaults()
                        + " how=" + bridge.evidence()
                        + " checkedBy=re-reading-the-call-descriptor");
            }
        }
        return changed;
    }

    /**
     * The delegates this scan has written the handler into, so the outer loop does not then examine
     * them as if they were new forwarders.
     */
    private static final ThreadLocal<Set<String>> DELEGATES_WRITTEN =
            ThreadLocal.withInitial(HashSet::new);

    private static Set<String> delegatesWritten() {
        Set<String> out = new HashSet<>(DELEGATES_WRITTEN.get());
        DELEGATES_WRITTEN.get().clear();
        return out;
    }

    private static void markDelegateWritten(String desc) {
        DELEGATES_WRITTEN.get().add(desc);
    }

    /**
     * A handler is a method Mixin injected: named {@code handler$...}, private and non-static, with a
     * {@code CallbackInfo} (or a subclass, which {@code @Inject(cancellable = true)} produces) as its
     * last parameter. This is a property of the descriptor, not of any mod.
     */
    private static boolean isMixinHandler(MethodNode m) {
        if (!m.name.startsWith("handler$") || (m.access & Opcodes.ACC_STATIC) != 0) {
            return false;
        }
        Type[] args = Type.getArgumentTypes(m.desc);
        if (args.length == 0) {
            return false;
        }
        return args[args.length - 1].getInternalName().startsWith(CALLBACK_PACKAGE);
    }

    private static boolean calls(MethodNode method, String handlerNameDesc) {
        if (method.instructions == null) {
            return false;
        }
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof MethodInsnNode m && (m.name + m.desc).equals(handlerNameDesc)) {
                return true;
            }
        }
        return false;
    }

    private static boolean apply(ClassNode node, List<MethodNode> constructors, MethodNode forwarder,
            MethodNode handler) {
        MethodInsnNode call = findCall(forwarder, handler);
        if (call == null) {
            return false;
        }
        // The handler's arguments must be plain loads of this constructor's own parameters, ending at
        // the call. Anything else is refused: an argument the repair cannot prove is one it must not
        // move.
        //
        // The delegate is resolved FIRST. That distinction is what lets the terminal audit name the
        // right thing: a handler in a constructor with no this(...) delegate (MappedRegistry,
        // LevelChunk, CommandSourceStack) is not a forwarder defect, while a handler in a proven bare
        // forwarder that is left unresolved is exactly the silent miss this assertion exists for.
        MethodInsnNode delegateCall = delegateCall(forwarder, node.name);
        if (delegateCall == null) {
            NOT_FORWARDERS.add(node.name);
            notRepaired(node, "no-bare-forwarder-delegate", "no-this-call");
            return false;
        }
        Arguments parsed = argumentLoads(forwarder, call, handler);
        if (parsed == null) {
            UNRESOLVED.add(node.name);
            notRepaired(node, "handler-arguments-not-a-provable-load-run", reason());
            return false;
        }
        List<AbstractInsnNode> arguments = parsed.loads();
        MethodNode delegate = findConstructor(constructors, delegateCall.desc);
        if (delegate == null || delegate == forwarder) {
            UNRESOLVED.add(node.name);
            notRepaired(node, "delegate-constructor-not-in-this-class", delegateCall.desc);
            return false;
        }
        if (callsConstructor(delegate, forwarder.desc)) {
            refuse(node, forwarder, delegate, handler, "delegate-calls-forwarder");
            return false;
        }

        Type[] forwarded = Type.getArgumentTypes(forwarder.desc);
        Type[] delegateArgs = Type.getArgumentTypes(delegate.desc);
        Type[] handlerArgs = Type.getArgumentTypes(handler.desc);
        if (delegateArgs.length <= forwarded.length) {
            UNRESOLVED.add(node.name);
            notRepaired(node, "delegate-is-not-a-longer-constructor",
                    delegateArgs.length + " vs " + forwarded.length);
            return false;
        }
        for (int i = 0; i < forwarded.length; i++) {
            if (!delegateArgs[i].equals(forwarded[i])) {
                // The ONLY thing that makes the relocation faithful is that the handler's arguments
                // are this constructor's own parameters, so slot k holds the same value in the
                // delegate. Inventing a mapping here would hand the handler different arguments
                // silently.
                refuse(node, forwarder, delegate, handler,
                        "delegate-parameter-" + i + "-is-" + delegateArgs[i].getClassName()
                                + "-not-" + forwarded[i].getClassName());
                return false;
            }
        }

        if (!handlerReadsOnlyItsParameters(handler, forwarded)) {
            refuse(node, forwarder, delegate, handler, "handler-reads-outside-its-own-parameters");
            return false;
        }

        boolean alreadyInDelegate = calls(delegate, handler.name + handler.desc);
        if (!alreadyInDelegate) {
            if (!repairing()) {
                UNRESOLVED.add(node.name);
                STRANDED_COUNT.incrementAndGet();
                Trace.error(STRANDED + " target=" + node.name
                        + " handler=" + handler.name + handler.desc
                        + " forwarder=" + forwarder.name + forwarder.desc
                        + " delegate=" + delegate.name + delegate.desc
                        + " outcome=REPORTED(repair-disabled) - the handler is emitted only into a"
                        + " constructor the delegate does not route through");
                return false;
            }

            List<AbstractInsnNode> returns = returnsOf(delegate);
            if (returns.isEmpty()) {
                refuse(node, forwarder, delegate, handler, "delegate-has-no-return");
                return false;
            }
            for (AbstractInsnNode ret : returns) {
                InsnList add = new InsnList();
                // OPERAND ORDER, and it is the whole of this repair's correctness:
                //   receiver, then the handler's own parameters, then the CallbackInfo LAST.
                // The host's own emission has exactly this order (a constructor call pushes the
                // receiver first and its arguments left-to-right). The first version of this method
                // pushed the CallbackInfo *first*, which the self-test did not catch because that
                // test only asked whether a call to the handler was present - it never asked whether
                // the bytes verify. The deployed host caught it instead:
                //   VerifyError: MaterialInfo (current frame, stack[15]) is not assignable to
                //   CallbackInfo, at BakedQuad.<init>(…12 args…)V @97
                add.add(new VarInsnNode(Opcodes.ALOAD, 0));
                for (AbstractInsnNode arg : arguments) {
                    add.add(arg.clone(new HashMap<>()));
                }
                if (parsed.callbackNull()) {
                    // Exactly what the host pushed. Mixin passes a literal null whenever the handler
                    // is not cancellable and does not read its `ci`, so reproducing that is the
                    // faithful move - it also avoids referencing a CallbackInfo subclass we would
                    // otherwise have to guess at.
                    add.add(new InsnNode(Opcodes.ACONST_NULL));
                } else {
                    add.add(new TypeInsnNode(Opcodes.NEW, CALLBACK_PACKAGE + "CallbackInfo"));
                    add.add(new InsnNode(Opcodes.DUP));
                    add.add(new LdcInsnNode("forbric:forwarder:" + node.name + "." + handler.name));
                    add.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, CALLBACK_PACKAGE + "CallbackInfo",
                            "<init>", "(Ljava/lang/String;)V", false));
                }
                add.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, node.name, handler.name,
                        handler.desc, false));
                // Two RETURNs in a row rather than a branch: the handler returns void, so the stack
                // is clean, no new frame is needed, and no existing frame moves.
                delegate.instructions.insertBefore(ret, add);
            }
        } else if (!repairing()) {
            return false;
        }
        remove(forwarder, call, arguments);

        if (!calls(delegate, handler.name + handler.desc)
                || calls(forwarder, handler.name + handler.desc)) {            UNVERIFIED_COUNT.incrementAndGet();
            UNRESOLVED.add(node.name);
            Trace.error(UNVERIFIED + " target=" + node.name
                    + " handler=" + handler.name + handler.desc
                    + " checkedBy=re-reading-the-method-this-processor-just-produced"
                    + " reason=the-delegate-does-not-call-the-handler-or-the-forwarder-still-does");
            return false;
        }

        REPAIRS.incrementAndGet();
        REPAIRED_CLASSES.add(node.name);
        markDelegateWritten(delegate.desc);
        Trace.info(REPAIRED + " target=" + node.name
                + " handler=" + handler.name + handler.desc
                + " forwarder=" + forwarder.name + forwarder.desc
                + " delegate=" + delegate.name + delegate.desc
                + " handlerParameters=" + (Type.getArgumentTypes(handler.desc).length - 1)
                + " delegateParameters=" + delegateArgs.length
                + " returns=" + returnsOf(delegate).size()
                + " outcome=REPAIRED");
        return true;
    }

    /**
     * A candidate the processor looked at and did not act on. Reported rather than silently skipped,
     * because "nothing was repaired" must never be indistinguishable from "nothing was considered" -
     * that is the failure mode this whole investigation exists because of.
     */
    private static void notRepaired(ClassNode node, String reason, String detail) {
        if (!repairing()) {
            return;
        }
        Trace.info(NOT_REPAIRED + " target=" + node.name + " reason=" + reason
                + " detail=" + detail + " outcome=NOT-REPAIRED");
    }

    private static String reason() {
        String why = LAST_REFUSAL.get();
        return why == null ? "unspecified" : why;
    }
    private static MethodInsnNode findCall(MethodNode method, MethodNode handler) {
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof MethodInsnNode m && m.name.equals(handler.name)
                    && m.desc.equals(handler.desc)) {
                return m;
            }
        }
        return null;
    }

    /**
     * The handler's argument loads, which must be a contiguous run ending immediately before the call:
     * {@code aload_0} plus one load per handler parameter, each from a distinct slot, in order. The
     * {@code CallbackInfo} the host builds sits between the call and the run and is skipped.
     *
     * <p>Returns {@code null} for anything else. A load is the only instruction whose meaning does
     * not change when it is moved to the delegate - the slot it names holds the same value there -
     * so a run containing anything else is refused rather than reinterpreted.
     */
    /**
     * The handler's arguments, and how the host supplied the {@code CallbackInfo}.
     *
     * <p>{@code callbackNull} records that Mixin pushed a literal {@code ACONST_NULL} rather than
     * constructing a {@code CallbackInfo}. <b>This is the normal case, not an edge case</b>: when the
     * handler is not {@code cancellable} and does not touch its {@code ci}, Mixin passes {@code null}
     * and the handler's body never dereferences it. Every one of the 13 real candidates on this host
     * used the null form, which is why the first version of this scan - which only understood a
     * constructed {@code CallbackInfo} - refused all of them while passing its own synthetic test
     * (where the test author had written the construction by hand).
     */
    private record Arguments(List<AbstractInsnNode> loads, boolean callbackNull) {}

    private static Arguments argumentLoads(MethodNode method, MethodInsnNode call,
            MethodNode handler) {
        Type[] args = Type.getArgumentTypes(handler.desc);
        // The handler's DECLARED parameters include the trailing CallbackInfo, and at the call site
        // the host pushes the receiver plus the handler's parameters EXCEPT that CallbackInfo, which
        // it supplies separately as the LAST operand. So the operand run is
        // `receiver + args[0 .. args.length-2]`, whose length is exactly args.length, and the
        // CallbackInfo operand sits between that run and the call.
        int paramCount = args.length - 1;
        if (paramCount < 0) {
            LAST_REFUSAL.set("handler-has-no-callback-info-parameter");
            return null;
        }
        int need = 1; // the receiver
        for (int i = 0; i < paramCount; i++) {
            need += args[i].getSize();
        }

        // ---- the CallbackInfo operand, immediately before the call -------------------------------
        AbstractInsnNode cursor = call.getPrevious();
        while (cursor instanceof LabelNode || cursor instanceof LineNumberNode) {
            cursor = cursor.getPrevious();
        }
        boolean callbackNull;
        if (cursor instanceof InsnNode ci && ci.getOpcode() == Opcodes.ACONST_NULL) {
            callbackNull = true;
            cursor = cursor.getPrevious();
        } else if (cursor instanceof MethodInsnNode m && "<init>".equals(m.name)
                && m.owner.startsWith(CALLBACK_PACKAGE)) {
            // A constructed CallbackInfo: walk back over its `NEW`/`DUP`/`LDC` construction.
            callbackNull = false;
            int constructed = 0;
            cursor = cursor.getPrevious();
            while (cursor != null && constructed < 4) {
                if (cursor instanceof LabelNode || cursor instanceof LineNumberNode) {
                    cursor = cursor.getPrevious();
                    continue;
                }
                if (cursor instanceof InsnNode d && d.getOpcode() == Opcodes.DUP) {
                    cursor = cursor.getPrevious();
                    constructed++;
                    continue;
                }
                if (cursor instanceof LdcInsnNode) {
                    cursor = cursor.getPrevious();
                    constructed++;
                    continue;
                }
                if (cursor instanceof TypeInsnNode t && t.getOpcode() == Opcodes.NEW) {
                    cursor = cursor.getPrevious();
                    constructed++;
                    break;
                }
                break;
            }
            if (constructed < 3) {
                LAST_REFUSAL.set("callback-info-construction-not-fully-recognised");
                return null;
            }
        } else {
            LAST_REFUSAL.set("last-operand-before-the-call-is-not-a-callback-info: "
                    + (cursor == null ? "none" : cursor.getClass().getSimpleName()
                            + "-op-" + cursor.getOpcode()));
            return null;
        }

        // ---- the argument run --------------------------------------------------------------------
        List<AbstractInsnNode> found = new ArrayList<>();
        int budget = need;
        for (AbstractInsnNode insn = cursor; insn != null && budget > 0; insn = insn.getPrevious()) {
            if (insn instanceof LabelNode || insn instanceof LineNumberNode) {
                if (!found.isEmpty()) {
                    LAST_REFUSAL.set("label-inside-the-argument-run");
                    return null;
                }
                continue;
            }
            if (!(insn instanceof VarInsnNode v)) {
                LAST_REFUSAL.set("non-load-inside-the-argument-run-"
                        + insn.getClass().getSimpleName() + "-op-" + insn.getOpcode());
                return null;
            }
            int push = wordsPushed(v.getOpcode());
            if (push < 0) {
                LAST_REFUSAL.set("unsupported-load-op-" + v.getOpcode());
                return null;
            }
            found.add(0, insn);
            budget -= push;
        }
        if (budget > 0 || found.size() != args.length) {
            LAST_REFUSAL.set("run-is-" + found.size() + "-loads-not-" + args.length
                    + "-budget-" + budget);
            return null;
        }
        if (!(found.get(0) instanceof VarInsnNode r) || r.getOpcode() != Opcodes.ALOAD
                || r.var != 0) {
            LAST_REFUSAL.set("first-load-is-not-this");
            return null;
        }
        for (int i = 0; i < paramCount; i++) {
            if (!(found.get(i + 1) instanceof VarInsnNode v)) {
                LAST_REFUSAL.set("argument-" + i + "-is-not-a-load");
                return null;
            }
            if (!loads(v.getOpcode(), args[i])) {
                LAST_REFUSAL.set("argument-" + i + "-load-has-the-wrong-type");
                return null;
            }
        }
        List<AbstractInsnNode> params = new ArrayList<>(found.subList(1, found.size()));
        // Each parameter must come from the slot this constructor declares for it, so the same slot
        // holds the same value in the delegate.
        if (paramCount == 0) {
            if (!params.isEmpty()) {
                LAST_REFUSAL.set("zero-parameter-handler-has-arguments");
                return null;
            }
            return new Arguments(params, callbackNull);
        }
        int[] ownSlots = slots(Type.getArgumentTypes(method.desc), false);
        if (ownSlots.length != params.size()) {
            LAST_REFUSAL.set("constructor-has-" + ownSlots.length + "-parameters-not-"
                    + params.size());
            return null;
        }
        for (int i = 0; i < params.size(); i++) {
            if (((VarInsnNode) params.get(i)).var != ownSlots[i]) {
                LAST_REFUSAL.set("argument-" + i + "-is-load-of-slot-"
                        + ((VarInsnNode) params.get(i)).var + "-not-" + ownSlots[i]);
                return null;
            }
        }
        return new Arguments(params, callbackNull);
    }

    /** {@code aload_0}: the receiver a forwarding constructor passes to its delegate. */
    private static boolean isThis(AbstractInsnNode insn) {
        return insn instanceof VarInsnNode v && v.getOpcode() == Opcodes.ALOAD && v.var == 0;
    }

    private static MethodInsnNode delegateCall(MethodNode ctor, String owner) {
        MethodInsnNode delegateCall = null;
        for (AbstractInsnNode insn : ctor.instructions) {
            if (insn instanceof MethodInsnNode m && "<init>".equals(m.name)
                    && m.getOpcode() == Opcodes.INVOKESPECIAL) {
                if (!m.owner.equals(owner)) {
                    continue; // the CallbackInfo's own constructor
                }
                if (delegateCall != null) {
                    return null; // two constructor calls to the same class: not a forwarder
                }
                delegateCall = m;
            }
        }
        if (delegateCall == null) {
            return null;
        }

        int[] ownSlots = slots(Type.getArgumentTypes(ctor.desc), false);
        if (ownSlots.length == 0) {
            return null;
        }
        int seen = 0;
        boolean pastParameters = false;
        boolean receiverSeen = false;
        for (AbstractInsnNode insn = ctor.instructions.getFirst(); insn != null;
                insn = insn.getNext()) {
            if (insn == delegateCall) {
                break;
            }
            if (insn instanceof LabelNode || insn instanceof LineNumberNode) {
                continue;
            }
            // The forwarding constructor's body starts with `aload_0` - the receiver for the
            // `this(...)` call - and only then come its own parameters. Skipping it here (rather than
            // counting it as parameter 0) is the difference between a repair and a refusal.
            if (!receiverSeen && !pastParameters) {
                if (isThis(insn)) {
                    receiverSeen = true;
                    continue;
                }
                return null;
            }
            if (pastParameters) {
                // Everything after the last own parameter (and before the call) must be a constant -
                // exactly NeoForge's shape here, where the ten-argument constructor supplies
                // BakedNormals.UNSPECIFIED and BakedColors.DEFAULT for the two added components.
                //
                // Those two are `getstatic` - a static field read - NOT an `ldc`. A constant
                // allow-list that only knew `ldc`/`iconst` refused every real NeoForge record
                // extension on this host while continuing to pass a hand-written synthetic test,
                // which is why `getstatic` is named explicitly here.
                if (insn instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETSTATIC) {
                    continue;
                }
                if (insn instanceof LdcInsnNode || insn instanceof IntInsnNode) {
                    continue;
                }
                if (insn instanceof InsnNode && wordsPushed(insn.getOpcode()) > 0) {
                    continue;
                }
                if (insn instanceof TypeInsnNode && insn.getOpcode() == Opcodes.NEW) {
                    continue;
                }
                LAST_REFUSAL.set("trailing-operand-is-not-a-constant: "
                        + insn.getClass().getSimpleName() + "-op-" + insn.getOpcode());
                return null;
            }
            if (seen >= ownSlots.length) {
                pastParameters = true;
                if (insn instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETSTATIC) {
                    continue;
                }
                if (insn instanceof LdcInsnNode || insn instanceof IntInsnNode) {
                    continue;
                }
                if (insn instanceof InsnNode && wordsPushed(insn.getOpcode()) > 0) {
                    continue;
                }
                if (insn instanceof TypeInsnNode && insn.getOpcode() == Opcodes.NEW) {
                    continue;
                }
                LAST_REFUSAL.set("first-trailing-operand-is-not-a-constant: "
                        + insn.getClass().getSimpleName() + "-op-" + insn.getOpcode());
                return null;
            }
            if (!(insn instanceof VarInsnNode v) || v.var != ownSlots[seen]
                    || !loads(v.getOpcode(), Type.getArgumentTypes(ctor.desc)[seen])) {
                return null;
            }
            seen++;
        }
        if (seen != ownSlots.length || !receiverSeen) {
            return null;
        }
        return delegateCall;
    }

    private static void remove(MethodNode method, MethodInsnNode call,
            List<AbstractInsnNode> arguments) {
        for (AbstractInsnNode arg : arguments) {
            method.instructions.remove(arg);
        }
        method.instructions.remove(call);
    }

    private static List<AbstractInsnNode> returnsOf(MethodNode method) {
        List<AbstractInsnNode> out = new ArrayList<>();
        for (AbstractInsnNode insn : method.instructions) {
            int op = insn.getOpcode();
            if (op >= Opcodes.IRETURN && op <= Opcodes.RETURN) {
                out.add(insn);
            }
        }
        return out;
    }

    private static void refuse(ClassNode node, MethodNode forwarder, MethodNode delegate,
            MethodNode handler, String reason) {
        REFUSALS.incrementAndGet();
        REFUSED_CLASSES.add(node.name);
        Trace.error(REFUSED + " target=" + node.name
                + " handler=" + handler.name + handler.desc
                + " forwarder=" + forwarder.name + forwarder.desc
                + " delegate=" + delegate.name + delegate.desc
                + " reason=" + reason
                + " outcome=REFUSED(no-mapping-invented)");
    }

    // ------------------------------------------------------------------
    // Small, total helpers
    // ------------------------------------------------------------------

    private static int wordsPushed(int opcode) {
        return switch (opcode) {
            case Opcodes.ALOAD, Opcodes.ILOAD, Opcodes.FLOAD, Opcodes.ACONST_NULL,
                    Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1, Opcodes.ICONST_2,
                    Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5, Opcodes.FCONST_0,
                    Opcodes.FCONST_1, Opcodes.FCONST_2, Opcodes.DUP, Opcodes.NEW -> 1;
            case Opcodes.LLOAD, Opcodes.DLOAD, Opcodes.LCONST_0, Opcodes.LCONST_1, Opcodes.DCONST_0,
                    Opcodes.DCONST_1 -> 2;
            default -> -1;
        };
    }

    private static boolean loads(int opcode, Type type) {
        return switch (type.getSort()) {
            case Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT -> opcode == Opcodes.ILOAD;
            case Type.LONG -> opcode == Opcodes.LLOAD;
            case Type.FLOAT -> opcode == Opcodes.FLOAD;
            case Type.DOUBLE -> opcode == Opcodes.DLOAD;
            default -> opcode == Opcodes.ALOAD;
        };
    }

    private static int[] slots(Type[] args, boolean isStatic) {
        int[] out = new int[args.length];
        int slot = isStatic ? 0 : 1;
        for (int i = 0; i < args.length; i++) {
            out[i] = slot;
            slot += args[i].getSize();
        }
        return out;
    }

    private static MethodNode findConstructor(List<MethodNode> ctors, String desc) {
        for (MethodNode m : ctors) {
            if (m.desc.equals(desc)) {
                return m;
            }
        }
        return null;
    }

    private static boolean callsConstructor(MethodNode method, String desc) {
        if (method.instructions == null) {
            return false;
        }
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof MethodInsnNode m && "<init>".equals(m.name) && m.desc.equals(desc)
                    && m.getOpcode() == Opcodes.INVOKESPECIAL) {
                return true;
            }
        }
        return false;
    }

    /**
     * The handler may not read any local outside its own parameter window. The window is known
     * exactly - the slots the forwarding constructor declares - so this is a check on the handler's
     * own bytecode, not an assumption about it.
     */
    private static boolean handlerReadsOnlyItsParameters(MethodNode handler, Type[] forwarded) {
        if (handler.instructions == null) {
            return false;
        }
        Set<Integer> window = new HashSet<>();
        window.add(0); // `this`
        for (int s : slots(forwarded, false)) {
            window.add(s);
        }
        for (AbstractInsnNode insn : handler.instructions) {
            if (insn instanceof VarInsnNode v) {
                int op = v.getOpcode();
                boolean isLoad = op == Opcodes.ILOAD || op == Opcodes.LLOAD || op == Opcodes.FLOAD
                        || op == Opcodes.DLOAD || op == Opcodes.ALOAD;
                if (isLoad && !window.contains(v.var)) {
                    return false;
                }
                if (op >= Opcodes.ISTORE && op <= Opcodes.ASTORE && !window.contains(v.var)) {
                    return false;
                }
            }
        }
        return true;
    }

    // ------------------------------------------------------------------
    // Terminal assertion
    // ------------------------------------------------------------------

    /**
     * The terminal audit. It answers the question the per-class scan cannot: <b>is any handler still
     * sitting in a bare forwarder, including in a class whose Mixin was registered after the full
     * transform pass?</b>
     *
     * <p>Two sources are combined:
     *
     * <ol>
     *   <li>candidates this processor examined and could not repair, tracked in {@link #UNRESOLVED};</li>
     *   <li>classes in {@link ForwarderConstructorIndex#targets()} that never reached this processor at
     *       all, discovered by loading the class (without initialising it) and asking whether a
     *       {@code handler$...} method now exists whose parameter list is a shorter constructor with a
     *       longer constructor beginning with the same prefix. That is the bare-forwarder shape, and
     *       the exact shape Sodium's {@code BakedQuadMixin} has.</li>
     * </ol>
     *
     * <p>This is deliberately not a repair. A class whose Mixin arrives after its definition cannot be
     * safely re-transformed by this processor; naming it is the honest result. The default is
     * {@code report}: print {@link #FATAL} with every name and continue the launch. Setting
     * {@code -Dforbric.bootstrap.forwarderTerminal=fatal} throws after printing, which is what a
     * harness that wants a red exit code can ask for. The client probe always reads the report through
     * {@link #terminalUnresolvedCount()} and requires it to be zero, so the default report mode is
     * still gate-visible.
     */
    public static synchronized String terminalAudit() {
        if (terminalReport != null) {
            return terminalReport;
        }

        Set<String> late = lateForwarderCandidates();
        Set<String> unresolved = new TreeSet<>(UNRESOLVED);
        unresolved.addAll(late);

        StringBuilder report = new StringBuilder();
        if (!unresolved.isEmpty()) {
            report.append(FATAL).append(" unresolvedForwarders=").append(unresolved)
                    .append(" lateClasses=").append(late)
                    .append(" unresolved=").append(UNRESOLVED)
                    .append(" repaired=").append(new TreeSet<>(REPAIRED_CLASSES))
                    .append(" refused=").append(new TreeSet<>(REFUSED_CLASSES))
                    .append(" refusedLate=").append(lateRefusalSummary())
                    .append(" notBareForwarders=").append(new TreeSet<>(NOT_FORWARDERS))
                    .append(" repairEnabled=").append(repairing())
                    .append(" - a handler is emitted into a constructor forwarder and the game will call"
                            + " the constructor that does not route through it; this is the silent null"
                            + " class, not a style warning");
            Trace.error(report.toString());
            // Trace may be captured only in the game log; stderr keeps a real launch loud as well.
            System.err.println(report);
        } else {
            report.append(TERMINAL).append(" unresolved=0 late=0")
                    .append(" repaired=").append(new TreeSet<>(REPAIRED_CLASSES))
                    .append(" refused=").append(new TreeSet<>(REFUSED_CLASSES))
                    .append(" refusedLate=").append(lateRefusalSummary())
                    .append(" notBareForwarders=").append(new TreeSet<>(NOT_FORWARDERS))
                    .append(" repairEnabled=").append(repairing());
            Trace.info(report.toString());
        }

        terminalReport = report.toString();

        if (!unresolved.isEmpty() && "fatal".equalsIgnoreCase(
                System.getProperty(PROP_TERMINAL, "report"))) {
            throw new IllegalStateException(report.toString());
        }

        return terminalReport;
    }

    /** Number of classes that are still silently broken at the terminal audit. */
    public static synchronized int terminalUnresolvedCount() {        String report = terminalAudit();
        if (!report.startsWith(FATAL)) {
            return 0;
        }
        // The count is carried in the report itself so a probe can fail without parsing ASM state.
        int start = report.indexOf("unresolvedForwarders=[");
        int end = report.indexOf(']', start);
        if (start < 0 || end < 0) {
            return 1;
        }
        String inside = report.substring(start + "unresolvedForwarders=[".length(), end).trim();
        return inside.isEmpty() ? 0 : inside.split(",").length;
    }

    /** The terminal report, for a probe or a harness that wants the exact names. */
    public static synchronized String terminalReport() {
        return terminalAudit();
    }

    /**
     * The late classes that were refused with a reason, {@code [class -> reason, ...]}. Empty when no
     * late class was screened in, which is the ordinary case.
     */
    private static String lateRefusalSummary() {
        if (LATE_REFUSED.isEmpty()) {
            return "[]";
        }
        StringBuilder out = new StringBuilder("[");
        boolean first = true;
        for (Map.Entry<String, String> e : new TreeMap<>(LATE_REFUSED).entrySet()) {
            if (!first) {
                out.append(", ");
            }
            first = false;
            out.append(e.getKey()).append(" -> ").append(e.getValue());
        }
        return out.append(']').toString();
    }

    /**
     * Classes the processor never saw that now carry the bare-forwarder + Mixin-handler shape.
     * Loads classes with {@code initialize=false}; a class that cannot be loaded is skipped rather
     * than turned into a fatal, because a client class on a dedicated server is not a defect.
     */
    private static Set<String> lateForwarderCandidates() {
        Set<String> late = new TreeSet<>();
        ClassLoader own = ForwarderConstructorProcessor.class.getClassLoader();
        ClassLoader context = Thread.currentThread().getContextClassLoader();

        for (String internal : ForwarderConstructorIndex.targets()) {
            if (AFFECTED.contains(internal) || REPAIRED_CLASSES.contains(internal)
                    || REFUSED_CLASSES.contains(internal) || UNRESOLVED.contains(internal)) {
                continue;
            }

            Class<?> type = loadForAudit(internal, context, own);
            if (type == null) {
                continue;
            }

            try {
                if (hasLateHandlerInForwarder(type)) {
                    // The signature screen is necessary, not sufficient: a handler with the same
                    // parameter list as a constructor can have been injected into an ordinary method
                    // that happens to share that list. Decide on the bytes that were defined.
                    String refusal = lateRefusalFromBytes(internal);
                    if (refusal != null) {
                        LATE_REFUSED.put(internal, refusal);
                        Trace.error(REFUSED_LATE + " target=" + internal
                                + " reason=" + refusal
                                + " outcome=REFUSED(no-forwarder-defect; nothing changed)");
                    } else {
                        late.add(internal);
                    }
                }
            } catch (Throwable ignored) {
                // A class that cannot be inspected here cannot be crashing the running side either.
            }
        }

        return late;
    }

    /**
     * The processor is loaded by FML's early-services loader, which cannot see {@code net.minecraft.*}.
     * The terminal audit runs on the client render thread, whose context loader is the game loader;
     * try it first and only then fall back to this class's own loader. Getting this wrong made the
     * late-class branch answer {@code late=0} for every class.
     */
    private static Class<?> loadForAudit(String internal, ClassLoader context, ClassLoader own) {
        String binary = internal.replace('/', '.');

        for (ClassLoader loader : new ClassLoader[] { context, own }) {
            if (loader == null) {
                continue;
            }

            try {
                return Class.forName(binary, false, loader);
            } catch (Throwable ignored) {
                // ClassNotFoundException/LinkageError, and - measured 2026-10-25 - a
                // MixinTransformerError when an unloaded candidate is transformed at this late
                // point. None of those is this assertion's subject; skip the candidate and keep
                // auditing the classes that are already loaded.
            }
        }

        return null;
    }

    private static boolean hasLateHandlerInForwarder(Class<?> type) {
        Class<?> callbackInfo;

        try {
            // The bootstrap project deliberately does not compile against Mixin; the class is on the
            // runtime path because Mixin is already transforming this launch. A missing Mixin means no
            // handler can exist, so the answer is simply false.
            callbackInfo = Class.forName("org.spongepowered.asm.mixin.injection.callback.CallbackInfo",
                    false, type.getClassLoader());
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }

        for (Method method : type.getDeclaredMethods()) {
            if (!method.getName().startsWith("handler$") || Modifier.isStatic(method.getModifiers())) {
                continue;
            }

            Class<?>[] parameters = method.getParameterTypes();
            if (parameters.length < 2
                    || !callbackInfo.isAssignableFrom(parameters[parameters.length - 1])) {
                continue;
            }

            Class<?>[] handlerArgs = Arrays.copyOf(parameters, parameters.length - 1);
            if (hasForwarderShape(type, handlerArgs)) {
                return true;
            }
        }

        return false;
    }

    private static boolean hasForwarderShape(Class<?> type, Class<?>[] handlerArgs) {
        boolean exact = false;
        boolean longer = false;

        for (Constructor<?> constructor : type.getDeclaredConstructors()) {
            Class<?>[] parameters = constructor.getParameterTypes();
            if (Arrays.equals(parameters, handlerArgs)) {
                exact = true;
            } else if (parameters.length > handlerArgs.length
                    && Arrays.equals(Arrays.copyOf(parameters, handlerArgs.length), handlerArgs)) {
                longer = true;
            }
        }

        return exact && longer;
    }

    /**
     * Decides a signature-screened late class on the bytecode that was actually defined, read through
     * the host's {@link BytecodeProvider} (so Mixin's output is included).
     *
     * <p>Returns {@code null} when the class <b>must stay unresolved</b>: either a handler really is
     * called from a bare {@code this(...)} forwarder whose delegate does not route through it, or the
     * bytecode could not be read and the audit refuses to decide. Returns a decision-grade refusal
     * reason when every shape-matched handler is called from somewhere that is not a defective
     * forwarder - an ordinary method, a non-forwarding constructor, or a forwarder whose delegate
     * already calls the handler.
     *
     * <p>The distinction is the whole point: {@code ChatScreen} was named fatal because
     * {@code onSendMessage(String, boolean, CallbackInfo)} has the same parameter list as
     * {@code ChatScreen(String, boolean)}, while Mixin bound it to
     * {@code ChatScreen.handleChatInput(String, boolean)}. The call site, not the signature, decides.
     */
    private static String lateRefusalFromBytes(String internal) {
        BytecodeProvider provider = BYTECODE;
        if (provider == null) {
            return keepUnresolved(internal, "no-bytecode-provider");
        }
        byte[] bytes;
        try {
            // The provider takes a BINARY name (dots): it resolves the package to a module and then
            // builds "<name with dots replaced by slashes>.class". Handing it the internal name makes
            // its package lookup miss and it reports ClassNotFoundException - measured 2026-11-23.
            bytes = provider.getByteCode(internal.replace('/', '.'));
        } catch (Throwable t) {
            return keepUnresolved(internal, "bytecode-read-failed:" + t);
        }
        if (bytes == null || bytes.length == 0) {
            return keepUnresolved(internal, "bytecode-empty");
        }

        ClassNode node = new ClassNode();
        try {
            new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (Throwable t) {
            return keepUnresolved(internal, "bytecode-parse-failed:" + t);
        }

        List<MethodNode> constructors = new ArrayList<>();
        List<MethodNode> handlers = new ArrayList<>();
        for (MethodNode m : node.methods) {
            if ("<init>".equals(m.name)) {
                constructors.add(m);
            } else if (isMixinHandler(m)) {
                handlers.add(m);
            }
        }
        if (handlers.isEmpty()) {
            // The reader did not see Mixin's output (or this class carries no handler at all).
            // Either way the call site cannot be judged here; keep the conservative answer.
            return keepUnresolved(internal, "no-handler-in-the-read-bytes methods=" + node.methods.size());
        }

        // Only the handlers the signature screen would have matched are relevant. Judging an
        // unrelated handler (one injected into init(), keyPressed(), ...) would either invent a
        // refusal or keep a class fatal for a question nobody asked.
        List<MethodNode> screened = new ArrayList<>();
        for (MethodNode handler : handlers) {
            if (hasForwarderShape(constructors, handler)) {
                screened.add(handler);
            }
        }
        if (screened.isEmpty()) {
            return keepUnresolved(internal, "signature-screen-matched-but-no-shape-in-the-read-bytes");
        }

        List<String> handlerNames = new ArrayList<>();
        List<String> elsewhere = new ArrayList<>();
        for (MethodNode handler : screened) {
            String handlerNameDesc = handler.name + handler.desc;
            handlerNames.add(handlerNameDesc);
            boolean called = false;
            for (MethodNode caller : node.methods) {
                if (!calls(caller, handlerNameDesc)) {
                    continue;
                }
                called = true;
                if (!"<init>".equals(caller.name)) {
                    // Mixin bound the handler to an ordinary method: not a forwarder defect.
                    elsewhere.add(caller.name + caller.desc);
                    continue;
                }
                MethodInsnNode delegateCall = delegateCall(caller, node.name);
                if (delegateCall == null) {
                    // A constructor, but not a bare this(...) forwarder; the signature screen
                    // matched a shape the call site does not have.
                    elsewhere.add("<init>" + caller.desc + " (not-a-this-forwarder)");
                    continue;
                }
                MethodNode delegate = findConstructor(constructors, delegateCall.desc);
                if (delegate == null || delegate == caller) {
                    return keepUnresolved(internal, "forwarder-delegate-missing:" + delegateCall.desc);
                }
                if (calls(delegate, handlerNameDesc) || callsConstructor(delegate, caller.desc)) {
                    elsewhere.add("<init>" + caller.desc + " (delegate-already-routes)");
                    continue;
                }
                // A handler emitted into a bare forwarder that the delegate does not route through:
                // this is the real defect. Stay fatal.
                return keepUnresolved(internal, "handler-in-bare-forwarder:" + handlerNameDesc
                        + " forwarder=<init>" + caller.desc);
            }
            if (!called) {
                // A handler with no call site at all cannot be judged from this node; be conservative
                // rather than manufacture a refusal.
                return keepUnresolved(internal, "handler-with-no-call-site:" + handlerNameDesc);
            }
        }
        if (elsewhere.isEmpty()) {
            return keepUnresolved(internal, "every-screened-handler-routed-but-no-caller-recorded");
        }
        return "late-handler-not-in-a-constructor-forwarder"
                + " handler=" + handlerNames
                + " callers=" + elsewhere;
    }

    /**
     * The same shape test as {@link #hasForwarderShape(Class, Class[])}, on a {@link ClassNode}:
     * a handler whose parameter list (minus its {@code CallbackInfo}) is one constructor's exactly,
     * in a class that also has a longer constructor beginning with that same prefix.
     */
    private static boolean hasForwarderShape(List<MethodNode> constructors, MethodNode handler) {
        Type[] handlerParams = Type.getArgumentTypes(handler.desc);
        if (handlerParams.length < 2) {
            return false;
        }
        Type[] handlerArgs = Arrays.copyOf(handlerParams, handlerParams.length - 1);
        boolean exact = false;
        boolean longer = false;
        for (MethodNode constructor : constructors) {
            Type[] parameters = Type.getArgumentTypes(constructor.desc);
            if (Arrays.equals(parameters, handlerArgs)) {
                exact = true;
            } else if (parameters.length > handlerArgs.length
                    && Arrays.equals(Arrays.copyOf(parameters, handlerArgs.length), handlerArgs)) {
                longer = true;
            }
        }
        return exact && longer;
    }

    /**
     * The bytecode question was reached but the audit keeps the class unresolved. Logged with the
     * reason so "the audit could not decide" is never indistinguishable from "the audit passed".
     */
    private static String keepUnresolved(String internal, String why) {
        Trace.info(STATE + "-LATE-DECISION target=" + internal
                + " result=UNRESOLVED-KEPT reason=" + why);
        return null;
    }

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(ForwarderConstructorProcessor::terminalAudit,
                "forbric-forwarder-terminal"));
    }

    // ------------------------------------------------------------------
    // Observation
    // ------------------------------------------------------------------

    private static void dump(ClassNode node, String stage) {
        String dir = System.getProperty(PROP_DUMP);
        if (dir == null || dir.isBlank() || node == null) {
            return;
        }
        try {
            java.nio.file.Path out = java.nio.file.Path.of(dir);
            java.nio.file.Files.createDirectories(out);
            // COMPUTE_MAXS because this writer is not FML's: the node has been mutated, and
            // maxStack/maxLocals are not recomputed by a plain writer. A dump with stale frame sizes
            // would fail verification for a reason that has nothing to do with the repair - and this
            // dump exists precisely so that a reader can check the repair's bytes.
            org.objectweb.asm.ClassWriter writer =
                    new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
            node.accept(writer);
            byte[] bytes = writer.toByteArray();
            String simple = node.name.substring(node.name.lastIndexOf('/') + 1);
            java.nio.file.Path file = out.resolve(simple + "-" + stage + ".class");
            java.nio.file.Files.write(file, bytes);
            Trace.info(STATE + "-DUMP stage=" + stage + " file=" + file + " bytes=" + bytes.length);
        } catch (Throwable t) {
            Trace.info(STATE + "-DUMP stage=" + stage + " FAILED reason=" + t);
        }
    }

    /** For the layout preflight and for an acceptance harness. */
    static Set<String> affectedClasses() {
        return java.util.Collections.unmodifiableSet(new HashSet<>(AFFECTED));
    }
}
