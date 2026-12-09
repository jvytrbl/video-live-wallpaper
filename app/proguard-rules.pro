# LivePaper R8 rules.
#
# Release builds are shrunk (unused library code and resources removed) and
# optimized, but NOT obfuscated: class and method names stay readable so the
# in-app crash reports remain useful without a mapping file.
#
# Nothing else needs keeping by hand: LivePaper uses no reflection, every
# component Android starts by name is declared in the manifest (AAPT keeps
# those automatically), views in layouts are kept the same way, and the
# libraries (Media3, Material, AndroidX) ship their own consumer rules.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod,*Annotation*
