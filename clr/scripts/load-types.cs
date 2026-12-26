// Loads every type of the given assemblies, compiles every method that is not generic, and runs every static initializer
// in a context of its own, as if it were the first thing an app touched: an object that reads itself while it is created
// throws, but only if nothing it needs was initialized before. ILVerify and NativeAOT do not warn about these.
//   dotnet run --file load-types.cs -- <assembly.dll>...        exit 1 if anything fails
// References come from the folder of the first assembly. Based on scripts/load-types.cs in BierDav/dotktx.compose.
#:property PublishAot=false
#:property Nullable=enable
using System.Reflection;
using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;
using System.Runtime.Loader;

var folder = Path.GetDirectoryName(Path.GetFullPath(args[0]))!;
string[] skiko = [.. Directory.GetFiles(folder, "libskiko*", SearchOption.AllDirectories)
    .Where(f => Path.GetExtension(f) == (OperatingSystem.IsMacOS() ? ".dylib" : ".so"))
    .OrderByDescending(f => f.Contains(RuntimeInformation.OSArchitecture.ToString(), StringComparison.OrdinalIgnoreCase))];
AssemblyLoadContext New()
{
    var context = new AssemblyLoadContext(null, isCollectible: true);
    context.Resolving += (c, n) => Path.Combine(folder, n.Name + ".dll") is var p && File.Exists(p) ? c.LoadFromAssemblyPath(p) : null;
    context.ResolvingUnmanagedDll += (_, n) => n.Contains("skiko") && skiko.Length > 0 ? NativeLibrary.Load(skiko[0]) : 0;
    return context;
}
const BindingFlags All = BindingFlags.DeclaredOnly | BindingFlags.Public | BindingFlags.NonPublic | BindingFlags.Instance | BindingFlags.Static;
int types = 0, methods = 0, initializers = 0, unchecked_ = 0;
var failures = new List<string>();
var shared = New();
foreach (var path in args.Select(Path.GetFullPath))
{
    var name = Path.GetFileNameWithoutExtension(path);
    Type?[] all;
    try { all = shared.LoadFromAssemblyPath(path).GetTypes(); }
    catch (ReflectionTypeLoadException e)
    {
        all = e.Types;
        failures.AddRange(e.LoaderExceptions.Select(x => $"TYPE   {name}: {x!.Message}").Distinct());
    }
    types += all.Length;
    var tokens = new List<int>();
    foreach (var type in all.OfType<Type>().Where(t => !t.ContainsGenericParameters))
    {
        if (type.TypeInitializer != null) tokens.Add(type.MetadataToken);
        foreach (var method in type.GetMembers(All).OfType<MethodBase>())
        {
            if (method.IsAbstract || method.ContainsGenericParameters || method.Attributes.HasFlag(MethodAttributes.PinvokeImpl)) continue;
            methods++;
            try { RuntimeHelpers.PrepareMethod(method.MethodHandle); }
            catch (Exception e) { failures.Add($"METHOD {name}: {type.FullName}.{method.Name}: {e.GetType().Name}: {e.Message.ReplaceLineEndings(" ")}"); }
        }
    }
    foreach (var token in tokens)
    {
        initializers++;
        var context = New();
        var type = context.LoadFromAssemblyPath(path).ManifestModule.ResolveType(token);
        try
        {
            // What Compose's host does first; some initializers create a Paint or a Path.
            if (skiko.Length > 0 && Path.Combine(folder, "DotKtX.AndroidX.Compose.Ui.Skiko.dll") is var ui && File.Exists(ui)
                && context.LoadFromAssemblyPath(path).GetReferencedAssemblies().Any(a => a.Name!.Contains("Compose.Ui") || a.Name.Contains("Skiko")))
                foreach (var host in context.LoadFromAssemblyPath(ui).GetExportedTypes())
                    host.GetMethod("registerSkikoComposeImplementation", BindingFlags.Public | BindingFlags.Static)?.Invoke(null, null);
            RuntimeHelpers.RunClassConstructor(type.TypeHandle);
        }
        catch (Exception e)
        {
            while (e.InnerException != null) e = e.InnerException;
            if (e is DllNotFoundException) unchecked_++;
            else failures.Add($"INIT   {name}: {type.FullName}: {e.GetType().Name}: {e.Message.ReplaceLineEndings(" ")} {e.StackTrace?.Split('\n').FirstOrDefault()?.Trim()}");
        }
        context.Unload();
    }
}
foreach (var failure in failures) Console.WriteLine(failure);
Console.WriteLine($"{args.Length} assemblies, {types} types, {methods} methods, {initializers} initializers: "
    + (failures.Count == 0 ? "no findings" : $"{failures.Count} failures") + (unchecked_ > 0 ? $"; {unchecked_} initializers NOT CHECKED, libskiko is missing" : ""));
return failures.Count > 0 ? 1 : unchecked_ > 0 ? 2 : 0;
