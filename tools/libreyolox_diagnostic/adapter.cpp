// SPDX-License-Identifier: Apache-2.0
// Resize semantics informed by Pillow 13.0.0 Resample.c; see PILLOW_LICENSE.txt (MIT-CMU).
// Standalone diagnostic prototype, not production code.
// Separable antialiased triangle filter with 22-bit fixed point; reference Pillow RGB BILINEAR.
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <iostream>
#include <limits>
#include <stdexcept>
#include <string>
#include <vector>
constexpr int S=416,N=3549,Q=1<<22;
struct Span {int start; std::vector<int> weights;};
struct Transform {int w,h,nw,nh; double ratio;};
Transform dimensions(int w,int h) {
  if(w<1||h<1||w>8192||h>8192||uint64_t(w)*h>16000000)throw std::invalid_argument("input dimensions");
  double r=std::min(double(S)/w,double(S)/h);
  return {w,h,std::max(1,int(w*r)),std::max(1,int(h*r)),r};
}
std::vector<Span> coefficients(int source,int target) {
  const double scale=double(source)/target, support=std::max(1.,scale);
  std::vector<Span> result;
  for(int i=0;i<target;++i){
    const double center=(i+0.5)*scale;
    const int start=std::max(0,int(center-support+0.5));
    const int end=std::min(source,int(center+support+0.5));
    std::vector<double> raw;double total=0;
    for(int j=start;j<end;++j){double a=std::max(0.,1.-std::abs((j-center+0.5)*(1./support)));raw.push_back(a);total+=a;}
    if(total<=0)throw std::runtime_error("empty filter");
    Span sp{start,{}};for(double a:raw)sp.weights.push_back(int(a/total*Q+0.5));result.push_back(std::move(sp));
  }
  return result;
}
uint8_t quantize(int64_t v){return uint8_t(std::clamp((v+Q/2)/Q,int64_t(0),int64_t(255)));}
std::vector<float> preprocess(const std::vector<uint8_t>& bytes,int w,int h,int channels,int stride,Transform& t){
  t=dimensions(w,h);
  if(channels!=3&&channels!=4)throw std::invalid_argument("channels");
  if(stride<w*channels || uint64_t(stride)*h!=bytes.size())throw std::invalid_argument("stride");
  auto xs=coefficients(w,t.nw),ys=coefficients(h,t.nh);
  std::vector<float> dst(size_t(3)*S*S,114.f);
  const bool horizontal_first=!((h-t.nh)>0&&(h-t.nh)>(w-t.nw)*2);
  if(horizontal_first){
    std::vector<uint8_t> tmp(size_t(t.nw)*h*3);
    for(int y=0;y<h;++y)for(int x=0;x<t.nw;++x)for(int c=0;c<3;++c){
      int64_t a=0;const auto& s=xs[x];for(size_t k=0;k<s.weights.size();++k)a+=int64_t(bytes[size_t(y)*stride+(s.start+k)*channels+c])*s.weights[k];
      tmp[(size_t(y)*t.nw+x)*3+c]=quantize(a);
    }
    for(int y=0;y<t.nh;++y)for(int x=0;x<t.nw;++x)for(int c=0;c<3;++c){
      int64_t a=0;const auto& s=ys[y];for(size_t k=0;k<s.weights.size();++k)a+=int64_t(tmp[(size_t(s.start+k)*t.nw+x)*3+c])*s.weights[k];
      dst[(size_t(2-c)*S+y)*S+x]=float(quantize(a));
    }
  } else {
    std::vector<uint8_t> tmp(size_t(w)*t.nh*3);
    for(int y=0;y<t.nh;++y)for(int x=0;x<w;++x)for(int c=0;c<3;++c){
      int64_t a=0;const auto& s=ys[y];for(size_t k=0;k<s.weights.size();++k)a+=int64_t(bytes[(size_t(s.start+k)*stride+x*channels+c)])*s.weights[k];
      tmp[(size_t(y)*w+x)*3+c]=quantize(a);
    }
    for(int y=0;y<t.nh;++y)for(int x=0;x<t.nw;++x)for(int c=0;c<3;++c){
      int64_t a=0;const auto& s=xs[x];for(size_t k=0;k<s.weights.size();++k)a+=int64_t(tmp[(size_t(y)*w+s.start+k)*3+c])*s.weights[k];
      dst[(size_t(2-c)*S+y)*S+x]=float(quantize(a));
    }
  }
  return dst;
}
enum class Contract {CocoDiagnostic80,FutureShelfOne};
struct Box {double x1,y1,x2,y2,score;int cls,row;};
double overlap(const Box&a,const Box&b){
  double i=std::max(0.,std::min(a.x2,b.x2)-std::max(a.x1,b.x1))*std::max(0.,std::min(a.y2,b.y2)-std::max(a.y1,b.y1));
  double u=(a.x2-a.x1)*(a.y2-a.y1)+(b.x2-b.x1)*(b.y2-b.y1)-i;
  return u>0?i/u:0.;
}
// Explicit declared class count, exact shape; no DFL fallback. All bad rows invalidate frame.
std::vector<Box> decode(const std::vector<float>& p,int rows,int cols,Contract contract,const Transform&t,double conf,double nms,int offx=0,int offy=0,int framew=0,int frameh=0){
  int classes=contract==Contract::CocoDiagnostic80?80:1;
  if(rows!=N||cols!=5+classes||p.size()!=size_t(rows)*cols)throw std::invalid_argument("tensor shape");
  if(!std::isfinite(conf)||!std::isfinite(nms)||conf<0||conf>1||nms<0||nms>1)throw std::invalid_argument("threshold");
  auto expected=dimensions(t.w,t.h);
  if(t.nw!=expected.nw||t.nh!=expected.nh||t.ratio!=expected.ratio)throw std::invalid_argument("transform");
  if(framew==0)framew=t.w;
  if(frameh==0)frameh=t.h;
  if(offx<0||offy<0||framew<t.w||frameh<t.h||offx>framew-t.w||offy>frameh-t.h)throw std::invalid_argument("tile");
  for(int i=0;i<rows;++i){
    const float* r=&p[size_t(i)*cols];
    for(int j=0;j<cols;++j)if(!std::isfinite(r[j])||(j>=4&&(r[j]<0||r[j]>1)))throw std::invalid_argument("invalid tensor value");
    if(r[2]<=0||r[3]<=0)throw std::invalid_argument("invalid extent");
  }
  std::vector<Box> boxes;
  for(int i=0;i<rows;++i){
    const float* r=&p[size_t(i)*cols];int best=0;for(int j=1;j<classes;++j)if(r[5+j]>r[5+best])best=j;
    double score=double(r[4])*r[5+best]; if(score<conf)continue;
    // Clip to actual tile bounds before mapping back to full frame.
    double x1=std::clamp((double(r[0])-double(r[2])*0.5)/t.ratio,0.,double(t.w))+offx;
    double y1=std::clamp((double(r[1])-double(r[3])*0.5)/t.ratio,0.,double(t.h))+offy;
    double x2=std::clamp((double(r[0])+double(r[2])*0.5)/t.ratio,0.,double(t.w))+offx;
    double y2=std::clamp((double(r[1])+double(r[3])*0.5)/t.ratio,0.,double(t.h))+offy;
    if(x2-x1<2||y2-y1<2)continue;
    boxes.push_back({x1/framew,y1/frameh,x2/framew,y2/frameh,score,best,i});
  }
  std::stable_sort(boxes.begin(),boxes.end(),[](auto&a,auto&b){return a.score>b.score;});
  std::vector<Box> kept;for(auto& b:boxes){bool suppress=false;for(auto& a:kept)if(overlap(a,b)>nms){suppress=true;break;}if(!suppress)kept.push_back(b);}
  return kept;
}
void check(bool b){if(!b)throw std::runtime_error("fixture failed");}
template<typename F>void rejects(F f){bool rejected=false;try{f();}catch(const std::invalid_argument&){rejected=true;}check(rejected);}
void tests(){
  auto t=dimensions(832,416);std::vector<float> p(N*6,0);
  for(int i=0;i<N;i++){p[i*6+2]=1;p[i*6+3]=1;}
  auto set=[&](int i,std::array<float,6> r){std::copy(r.begin(),r.end(),p.begin()+i*6);};
  set(0,{10,10,40,40,.9f,.8f});set(1,{10,10,40,40,.8f,.8f});set(2,{300,100,20,40,.8f,.2f});set(3,{200,380,20,20,.99f,.9f});
  auto b=decode(p,N,6,Contract::FutureShelfOne,t,.25,.45);
  check(b.size()==1&&b[0].row==0&&b[0].cls==0&&std::abs(b[0].score-.72)<1e-6&&b[0].x1==0&&b[0].y1==0&&std::abs(b[0].x2-60./832)<1e-8&&std::abs(b[0].y2-60./416)<1e-8);
  auto tile=decode(p,N,6,Contract::FutureShelfOne,t,.25,.45,10,20,1000,600);check(tile.size()==1&&std::abs(tile[0].x1-.01)<1e-8&&std::abs(tile[0].y1-20./600)<1e-8);
  rejects([&]{decode(p,N,6,Contract::CocoDiagnostic80,t,.25,.45);});
  rejects([&]{decode(p,3548,6,Contract::FutureShelfOne,t,.25,.45);});
  rejects([&]{decode(p,N,6,Contract::FutureShelfOne,t,NAN,.45);});
  rejects([&]{decode(p,N,6,Contract::FutureShelfOne,t,.25,.45,200,0,832,416);});
  p[20*6+5]=NAN;rejects([&]{decode(p,N,6,Contract::FutureShelfOne,t,.25,.45);});
  p[20*6+5]=1.1f;rejects([&]{decode(p,N,6,Contract::FutureShelfOne,t,.25,.45);});
  p[20*6+5]=0;p[20*6+2]=0;rejects([&]{decode(p,N,6,Contract::FutureShelfOne,t,.25,.45);});
  std::vector<float> coco(N*85,0);for(int i=0;i<N;i++){coco[i*85+2]=1;coco[i*85+3]=1;}
  coco[0]=100;coco[1]=100;coco[2]=40;coco[3]=50;coco[4]=.8f;coco[5+10]=.3f;coco[5+39]=.9f;
  auto c=decode(coco,N,85,Contract::CocoDiagnostic80,t,.25,.45);check(c.size()==1&&c[0].cls==39&&std::abs(c[0].score-.72)<1e-6);
  Transform q;rejects([&]{preprocess({},0,1,3,3,q);});rejects([&]{preprocess({},1,1,2,2,q);});rejects([&]{preprocess({1,2,3},1,1,3,4,q);});
  std::cout<<"PASS C++ typed decode and input guards\n";
}
int main(int argc,char**argv){try{
  if(argc==1){tests();return 0;}
  if(argc!=5)throw std::invalid_argument("args");
  int w=std::stoi(argv[1]),h=std::stoi(argv[2]),c=std::stoi(argv[3]),stride=std::stoi(argv[4]);
  dimensions(w,h);if((c!=3&&c!=4)||stride<w*c||uint64_t(stride)*h>80000000)throw std::invalid_argument("input layout");
  std::vector<uint8_t> data(size_t(stride)*h);std::cin.read(reinterpret_cast<char*>(data.data()),data.size());if(size_t(std::cin.gcount())!=data.size()||std::cin.peek()!=EOF)throw std::invalid_argument("input size");
  Transform t;auto f=preprocess(data,w,h,c,stride,t);std::cout.write(reinterpret_cast<const char*>(f.data()),f.size()*sizeof(float));return 0;
}catch(const std::exception&e){std::cerr<<e.what()<<"\n";return 1;}}
