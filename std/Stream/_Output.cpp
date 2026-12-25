#pragma once
#include "C:\Users\Ivan\Desktop\Lumen\compiler\runtime\lumen_rt.h"

rt::Box lf_lumen_stream_write(rt::Ctx ctx, const std::vector<rt::Box>& args) {
    rt::print(rt::auto_get(ctx, rt::derefval(args.at(0))));
    return rt::Box::null();
}

rt::Box lf_lumen_stream_flush(rt::Ctx, const std::vector<rt::Box>&) {
    std::cout.flush();
    return rt::Box::null();
}
